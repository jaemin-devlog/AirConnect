package univ.airconnect.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import univ.airconnect.groupmatching.domain.GTeamSize;
import univ.airconnect.groupmatching.repository.GTemporaryTeamRoomRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 관리자 화면의 대기열 관찰.
 * 매칭 대기열은 MySQL의 QUEUE_WAITING 행 하나뿐이라(별도 Redis 대기열 없음), 대기 순서(queuedAt, id)를 그대로 읽는다.
 * 읽기만 하고 대기열을 고치지 않는다.
 */
@Component
@RequiredArgsConstructor
public class AdminGroupQueueObserver {
    static final int SAMPLE_LIMIT = 1000;
    private final GTemporaryTeamRoomRepository temporaryTeamRoomRepository;

    public AdminGroupMatchingDtos.Queue observe(GTeamSize size, Long teamId) {
        return observeMany(size, List.of(teamId)).get(teamId);
    }

    public Map<Long, AdminGroupMatchingDtos.Queue> observeMany(GTeamSize size, Collection<Long> teamIds) {
        if (teamIds.isEmpty()) return Map.of();
        try {
            List<Long> waitingIds = temporaryTeamRoomRepository.findQueueWaitingRoomIds(size);
            long length = waitingIds.size();
            boolean truncated = length > SAMPLE_LIMIT;
            int count = (int) Math.min(length, SAMPLE_LIMIT);
            Map<Long, Integer> positions = new HashMap<>();
            for (int i = 0; i < count; i++) {
                positions.putIfAbsent(waitingIds.get(i), i + 1);
            }
            Map<Long, AdminGroupMatchingDtos.Queue> result = new HashMap<>();
            Instant observedAt = Instant.now();
            for (Long id : teamIds) {
                Integer position = positions.get(id);
                String presence = position != null ? "FOUND" : truncated ? "OUTSIDE_SAMPLE" : "NOT_OBSERVED";
                result.put(id, new AdminGroupMatchingDtos.Queue(presence, length, count, truncated,
                        position, position != null ? 1 : 0, 0, observedAt));
            }
            return result;
        } catch (RuntimeException ignored) {
            // DB 오류 내용(주소, 값)을 화면에 노출하지 않는다.
            return unavailable(teamIds);
        }
    }

    private Map<Long, AdminGroupMatchingDtos.Queue> unavailable(Collection<Long> ids) {
        Map<Long, AdminGroupMatchingDtos.Queue> result = new HashMap<>();
        var observation = new AdminGroupMatchingDtos.Queue("UNAVAILABLE", null, 0, false, null, 0, 0, Instant.now());
        ids.forEach(id -> result.put(id, observation));
        return result;
    }
}
