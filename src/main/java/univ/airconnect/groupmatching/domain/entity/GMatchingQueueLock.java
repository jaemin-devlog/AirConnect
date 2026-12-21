package univ.airconnect.groupmatching.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import univ.airconnect.groupmatching.domain.GTeamSize;

import java.time.LocalDateTime;

/**
 * 팀 인원(2인, 3인)별 매칭 대기열 락 행.
 * 대기열에 들어오고 나가는 모든 변경(시작, 중지, 해산, 매칭)은 이 행을 먼저 FOR UPDATE로 잡고,
 * 그다음에 팀 행을 잠근다. 락은 트랜잭션이 커밋될 때 함께 풀린다.
 */
@Entity
@Table(name = "matching_queue_locks")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class GMatchingQueueLock {

    @Id
    @Column(name = "team_size", length = 20)
    private String teamSize;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public static GMatchingQueueLock of(GTeamSize teamSize) {
        GMatchingQueueLock lock = new GMatchingQueueLock();
        lock.teamSize = teamSize.name();
        lock.createdAt = LocalDateTime.now();
        return lock;
    }
}
