package univ.airconnect.groupmatching.repository;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import univ.airconnect.groupmatching.domain.entity.GMatchingQueueLock;

import java.util.Optional;

@Repository
public interface GMatchingQueueLockRepository extends JpaRepository<GMatchingQueueLock, String> {

    /** 요청 경로: 앞선 트랜잭션이 커밋할 때까지 기다렸다가 잡는다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from GMatchingQueueLock l where l.teamSize = :teamSize")
    Optional<GMatchingQueueLock> findForUpdate(@Param("teamSize") String teamSize);

    /** 워커 경로: 다른 트랜잭션이 잡고 있으면 기다리지 않고 건너뛴다(SKIP LOCKED). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("select l from GMatchingQueueLock l where l.teamSize = :teamSize")
    Optional<GMatchingQueueLock> findForUpdateSkipLocked(@Param("teamSize") String teamSize);
}
