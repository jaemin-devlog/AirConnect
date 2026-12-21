package univ.airconnect.chat.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import univ.airconnect.chat.domain.entity.ChatMessage;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatMessage m SET m.senderNickname = :replacement WHERE m.senderId = :senderId")
    int anonymizeSenderNickname(@Param("senderId") Long senderId,
                                @Param("replacement") String replacement);

    // Source validation deliberately avoids loading either current or legacy message content.
    @Query("SELECT m.id AS id, m.roomId AS roomId, m.senderId AS senderId FROM ChatMessage m WHERE m.id = :id")
    Optional<ReportMessageSource> findReportSourceById(@Param("id") Long id);

    interface ReportMessageSource {
        Long getId();
        Long getRoomId();
        Long getSenderId();
    }

    List<ChatMessage> findByRoomIdOrderByCreatedAtAsc(Long roomId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM ChatMessage m WHERE m.id = :messageId")
    Optional<ChatMessage> findByIdForUpdate(@Param("messageId") Long messageId);

    /**
     * 잠그지 않고 읽는다. 전송은 이 조회 전에 보낸 사람(users) 행을 FOR UPDATE로 잡으므로 같은 사람의 재시도는 이미 직렬화돼 있고,
     * 키에 sender_id가 들어 있어 다른 사람과는 겹치지 않는다. 예전의 FOR UPDATE는 없는 키를 찾을 때 유니크 인덱스에 gap lock을 걸어,
     * 다른 방의 동시 INSERT와 교착(MySQL 1213)을 만들었다. 유니크 제약은 마지막 방어선으로 그대로 둔다.
     */
    @Query("SELECT m FROM ChatMessage m " +
            "WHERE m.roomId = :roomId AND m.senderId = :senderId " +
            "AND m.clientMessageId = :clientMessageId")
    Optional<ChatMessage> findByRoomIdAndSenderIdAndClientMessageId(@Param("roomId") Long roomId,
                                                                    @Param("senderId") Long senderId,
                                                                    @Param("clientMessageId") String clientMessageId);

    @Query("SELECT m FROM ChatMessage m " +
            "WHERE m.roomId = :roomId " +
            "AND (:lastId IS NULL OR m.id < :lastId) " +
            "ORDER BY m.id DESC")
    List<ChatMessage> findMessagesCursor(@Param("roomId") Long roomId,
                                         @Param("lastId") Long lastId,
                                         Pageable pageable);

    @Query("SELECT m FROM ChatMessage m WHERE m.id IN (" +
            "SELECT MAX(m2.id) FROM ChatMessage m2 WHERE m2.roomId IN :roomIds GROUP BY m2.roomId)")
    List<ChatMessage> findLatestMessagesByRoomIds(@Param("roomIds") List<Long> roomIds);

    @Query("SELECT m.roomId as roomId, COUNT(m.id) as unreadCount " +
            "FROM ChatMessage m, ChatRoomMember crm " +
            "WHERE m.roomId = crm.chatRoom.id " +
            "AND crm.user.id = :userId " +
            "AND crm.hiddenAt IS NULL " +
            "AND m.senderId <> :userId " +
            "AND m.deleted = false " +
            "AND m.type IN ('TEXT', 'IMAGE') " +
            "AND m.createdAt >= crm.joinedAt " +
            "AND (crm.lastReadMessageId IS NULL OR m.id > crm.lastReadMessageId) " +
            "GROUP BY m.roomId")
    List<Object[]> countUnreadByUserId(@Param("userId") Long userId);

    /** countUnreadByUserId와 같은 조건을 한 방의 멤버 전원에 대해 한 번에 센다. 결과: [userId, unreadCount] */
    @Query("SELECT crm.user.id, COUNT(m.id) " +
            "FROM ChatRoomMember crm, ChatMessage m " +
            "WHERE crm.chatRoom.id = :roomId " +
            "AND m.roomId = :roomId " +
            "AND crm.hiddenAt IS NULL " +
            "AND m.senderId <> crm.user.id " +
            "AND m.deleted = false " +
            "AND m.type IN ('TEXT', 'IMAGE') " +
            "AND m.createdAt >= crm.joinedAt " +
            "AND (crm.lastReadMessageId IS NULL OR m.id > crm.lastReadMessageId) " +
            "GROUP BY crm.user.id")
    List<Object[]> countUnreadByRoomIdGroupByUser(@Param("roomId") Long roomId);

    Optional<ChatMessage> findTopByRoomIdOrderByIdDesc(Long roomId);

    Optional<ChatMessage> findTopByRoomIdAndDeletedFalseOrderByIdDesc(Long roomId);

    long countByDeletedFalse();

    long countByRoomId(Long roomId);

    Page<ChatMessage> findByRoomIdOrderByCreatedAtDesc(Long roomId, Pageable pageable);

    Page<ChatMessage> findByRoomIdAndCreatedAtBetween(Long roomId,
                                                      LocalDateTime from,
                                                      LocalDateTime to,
                                                      Pageable pageable);

    @Query("SELECT m FROM ChatMessage m, ChatRoomMember crm " +
            "WHERE m.roomId = :roomId " +
            "AND crm.chatRoom.id = m.roomId " +
            "AND crm.user.id = :userId " +
            "AND crm.hiddenAt IS NULL " +
            "AND m.senderId <> :userId " +
            "AND m.deleted = false " +
            "AND m.type IN ('TEXT', 'IMAGE') " +
            "AND m.createdAt >= crm.joinedAt " +
            "AND (:lastReadMessageId IS NULL OR m.id > :lastReadMessageId) " +
            "ORDER BY m.id ASC")
    List<ChatMessage> findUnreadIncomingMessages(@Param("roomId") Long roomId,
                                                 @Param("userId") Long userId,
                                                 @Param("lastReadMessageId") Long lastReadMessageId);

    @Query("SELECT m FROM ChatMessage m, ChatRoomMember crm " +
            "WHERE m.roomId = :roomId " +
            "AND crm.chatRoom.id = m.roomId " +
            "AND crm.user.id = :userId " +
            "AND crm.hiddenAt IS NULL " +
            "AND m.senderId <> :userId " +
            "AND m.deleted = false " +
            "AND m.type IN ('TEXT', 'IMAGE') " +
            "AND m.createdAt >= crm.joinedAt " +
            "AND (:previousLastReadMessageId IS NULL OR m.id > :previousLastReadMessageId) " +
            "AND m.id <= :newLastReadMessageId " +
            "ORDER BY m.id ASC")
    List<ChatMessage> findNewlyReadIncomingMessages(@Param("roomId") Long roomId,
                                                    @Param("userId") Long userId,
                                                    @Param("previousLastReadMessageId") Long previousLastReadMessageId,
                                                    @Param("newLastReadMessageId") Long newLastReadMessageId);

    int countByRoomIdAndIdGreaterThan(Long roomId, Long lastReadMessageId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE ChatMessage m SET m.readAt = :readAt " +
            "WHERE m.roomId = :roomId AND m.senderId <> :userId AND m.readAt IS NULL")
    int markIncomingMessagesRead(@Param("roomId") Long roomId,
                                 @Param("userId") Long userId,
                                 @Param("readAt") LocalDateTime readAt);
}
