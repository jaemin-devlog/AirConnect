-- 그룹매칭 대기열을 MySQL 하나로 통합(Redis 대기열과 Redis 락 제거). 새 서버 시작 전에 실행한다. MySQL 8 기준, 재실행 가능.
-- 대기열의 기준은 원래부터 matching_temporary_team_rooms.status = 'QUEUE_WAITING' 행이므로 옮길 데이터는 없다.
-- 인원(2인, 3인)별 락 행만 만든다. 대기열을 바꾸는 트랜잭션은 이 행을 먼저 FOR UPDATE로 잡는다.
CREATE TABLE IF NOT EXISTS matching_queue_locks (
    team_size  VARCHAR(20) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (team_size)
) ENGINE = InnoDB;

INSERT IGNORE INTO matching_queue_locks (team_size, created_at) VALUES
    ('TWO', NOW(6)),
    ('THREE', NOW(6));

-- 배포 뒤 남은 Redis 키(matching:queue:TWO, matching:queue:THREE, matching:queue:token:*, matching:queue:process-lock:*)는
-- 더 이상 읽지 않는다. 지워도 되고 남겨 둬도 동작에는 영향이 없다.
