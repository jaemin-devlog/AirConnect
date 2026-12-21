package univ.airconnect.groupmatching.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import univ.airconnect.analytics.domain.AnalyticsEventType;
import univ.airconnect.analytics.service.AnalyticsService;
import univ.airconnect.auth.exception.AuthErrorCode;
import univ.airconnect.auth.exception.AuthException;
import univ.airconnect.chat.domain.entity.ChatRoom;
import univ.airconnect.chat.service.ChatService;
import univ.airconnect.global.error.BusinessException;
import univ.airconnect.global.error.ErrorCode;
import univ.airconnect.groupmatching.domain.GMatchResultStatus;
import univ.airconnect.groupmatching.domain.GTeamGender;
import univ.airconnect.groupmatching.domain.GTeamSize;
import univ.airconnect.groupmatching.domain.GTemporaryTeamRoomStatus;
import univ.airconnect.groupmatching.domain.entity.GFinalGroupChatRoom;
import univ.airconnect.groupmatching.domain.entity.GMatchingQueueLock;
import univ.airconnect.groupmatching.domain.entity.GMatchResult;
import univ.airconnect.groupmatching.domain.entity.GTemporaryTeamMember;
import univ.airconnect.groupmatching.domain.entity.GTemporaryTeamRoom;
import univ.airconnect.groupmatching.repository.GFinalGroupChatRoomRepository;
import univ.airconnect.groupmatching.repository.GMatchResultRepository;
import univ.airconnect.groupmatching.repository.GMatchingQueueLockRepository;
import univ.airconnect.groupmatching.repository.GTemporaryTeamMemberRepository;
import univ.airconnect.groupmatching.repository.GTemporaryTeamRoomRepository;
import univ.airconnect.matching.dto.response.MatchingCandidateResponse;
import univ.airconnect.moderation.service.UserBlockPolicyService;
import univ.airconnect.iap.domain.entity.TicketLedger;
import univ.airconnect.iap.repository.TicketLedgerRepository;
import univ.airconnect.notification.domain.NotificationType;
import univ.airconnect.notification.service.NotificationService;
import univ.airconnect.user.domain.Gender;
import univ.airconnect.user.domain.entity.User;
import univ.airconnect.user.domain.entity.UserProfile;
import univ.airconnect.user.dto.response.UserProfileResponse;
import univ.airconnect.user.repository.UserProfileRepository;
import univ.airconnect.user.repository.UserRepository;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GMatchingService {

    private static final Set<GTemporaryTeamRoomStatus> ACTIVE_ROOM_STATUSES = EnumSet.of(
            GTemporaryTeamRoomStatus.OPEN,
            GTemporaryTeamRoomStatus.READY_CHECK,
            GTemporaryTeamRoomStatus.QUEUE_WAITING,
            GTemporaryTeamRoomStatus.MATCHED
    );

    private static final Set<GMatchResultStatus> ACTIVE_MATCH_STATUSES = EnumSet.of(
            GMatchResultStatus.MATCHED,
            GMatchResultStatus.FINAL_ROOM_CREATED
    );

    private static final int FULL_QUEUE_SCAN = -1;
    private static final SecureRandom INVITE_CODE_RANDOM = new SecureRandom();
    private static final Duration MATCH_FINALIZATION_DELAY = Duration.ofSeconds(1);
    private static final String MATCH_COMPLETED_FINAL_CHAT_CREATED_MESSAGE =
            "\uB9E4\uCE6D\uC774 \uC644\uB8CC\uB418\uC5C8\uC2B5\uB2C8\uB2E4. \uCD5C\uC885 \uADF8\uB8F9 \uCC44\uD305\uBC29\uC774 \uC0DD\uC131\uB418\uC5C8\uC2B5\uB2C8\uB2E4.";

    private final GTemporaryTeamRoomRepository temporaryTeamRoomRepository;
    private final GTemporaryTeamMemberRepository temporaryTeamMemberRepository;
    private final GMatchResultRepository matchResultRepository;
    private final GFinalGroupChatRoomRepository finalGroupChatRoomRepository;
    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final ChatService chatService;
    private final GMatchingEventPublisher matchingEventPublisher;
    private final NotificationService notificationService;
    private final ObjectMapper objectMapper;
    private final GMatchingQueueLockRepository queueLockRepository;
    private final AnalyticsService analyticsService;
    private final TicketLedgerRepository ticketLedgerRepository;
    private final PlatformTransactionManager transactionManager;
    private final UserBlockPolicyService userBlockPolicyService;

    /** 락 행이 있는 것을 확인한 팀 인원. 서버가 뜬 뒤 인원별로 한 번만 확인한다. */
    private final Set<GTeamSize> knownQueueLockRows = ConcurrentHashMap.newKeySet();

    @Value("${app.upload.profile-image-url-base:http://localhost:8080/api/v1/users/profile-images}")
    private String imageUrlBase;

    /** 초대 코드 전용 팀을 생성한다. 채팅방은 매칭 성사 후에만 만든다. */
    @Transactional
    public GTemporaryTeamRoom createTemporaryTeamRoom(Long leaderUserId, GTeamSize teamSize) {
        userRepository.findByIdForUpdate(leaderUserId)
                .orElseThrow(() -> new AuthException(AuthErrorCode.USER_NOT_FOUND));
        ensureUserHasNoActiveTeamRoom(leaderUserId);
        GTeamGender teamGender = resolveUserTeamGender(leaderUserId);
        GTemporaryTeamRoom teamRoom = GTemporaryTeamRoom.createInviteOnly(leaderUserId, teamGender, teamSize);
        teamRoom.assignInviteCode(generateUniqueInviteCode());
        temporaryTeamRoomRepository.save(teamRoom);
        temporaryTeamMemberRepository.save(GTemporaryTeamMember.create(teamRoom.getId(), leaderUserId, true));
        analyticsService.trackServerEvent(AnalyticsEventType.TEAM_ROOM_CREATED, leaderUserId,
                Map.of("teamRoomId", teamRoom.getId(), "teamSize", teamSize.name(),
                        "teamGender", teamGender.name()));
        return teamRoom;
    }

    /**
     * 초대 코드로 임시 팀방에 입장한다.
     */
    @Transactional
    public GTemporaryTeamRoom joinRoomByInviteCode(String inviteCode, Long userId) {
        if (inviteCode == null || inviteCode.isBlank()) {
            throw new BusinessException(ErrorCode.INVITE_CODE_REQUIRED);
        }

        GTemporaryTeamRoom teamRoom = temporaryTeamRoomRepository.findByInviteCode(inviteCode.trim().toUpperCase(java.util.Locale.ROOT))
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_INVITE_CODE));

        teamRoom = temporaryTeamRoomRepository.findByIdForUpdate(teamRoom.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));

        if (!Objects.equals(teamRoom.getInviteCode(), inviteCode.trim().toUpperCase(java.util.Locale.ROOT))) {
            throw new BusinessException(ErrorCode.INVALID_INVITE_CODE);
        }
        return joinTeamRoomInternal(teamRoom, userId);
    }

    @Transactional
    public GTemporaryTeamRoom generateInviteCode(Long teamRoomId, Long requestUserId) {
        GTemporaryTeamRoom teamRoom = temporaryTeamRoomRepository.findByIdForUpdate(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));

        validateLeaderMembership(teamRoom, teamRoomId, requestUserId);
        teamRoom.assignInviteCode(generateUniqueInviteCode());
        matchingEventPublisher.publishStatus(teamRoomId, teamRoom.getDisplayStatus().name());
        return teamRoom;
    }

    @Transactional(readOnly = true)
    public MatchingCandidateResponse getTeamMemberProfile(
            Long teamRoomId,
            Long requestUserId,
            Long targetUserId
    ) {
        temporaryTeamRoomRepository.findById(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));
        validateActiveMembership(teamRoomId, requestUserId);

        if (Objects.equals(requestUserId, targetUserId)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "본인 프로필은 이 API로 조회할 수 없습니다.");
        }

        boolean activeTargetMember = temporaryTeamMemberRepository.existsByTeamRoomIdAndUserIdAndLeftAtIsNull(
                teamRoomId,
                targetUserId
        );
        if (!activeTargetMember) {
            throw new BusinessException(ErrorCode.TEAM_MEMBER_NOT_FOUND);
        }

        if (userBlockPolicyService.hasBlockRelation(requestUserId, targetUserId)) {
            throw new BusinessException(ErrorCode.USER_BLOCKED_INTERACTION);
        }
        User targetUser = findUserWithProfileOrThrow(targetUserId);
        return toMatchingCandidateResponse(targetUser);
    }

    /**
     * Step 3. 방장이 매칭을 시작하고 대기열(MySQL QUEUE_WAITING)에 등록한다.
     * - DB 상태를 QUEUE_WAITING 으로 바꾼다.
     * - 잠금 순서: 인원별 큐 락 → 자기 팀 행 → 대기 중인 다른 팀 행(PK 순서). 대기열을 바꾸는 모든 경로가 같은 순서다.
     * - 등록 직후 가능한 매칭을 즉시 연속 처리한다.
     */
    public QueueSnapshot startMatching(Long teamRoomId, Long requestUserId) {
        GTeamSize teamSize = prepareQueueLock(teamRoomId);
        StartOutcome outcome = inQueueTransaction(() -> startMatchingUnderQueueLock(teamRoomId, requestUserId, teamSize));
        if (outcome.newlyQueued()) {
            // 분석 이벤트는 REQUIRES_NEW라 DB 연결을 하나 더 빌린다. 큐 락과 팀 행 락을 쥔 채 빌리면
            // 락을 기다리며 연결을 쥔 요청들 때문에 풀이 바닥나 서로 막히므로, 커밋해 연결을 돌려준 뒤에 남긴다.
            trackCommitted(
                    AnalyticsEventType.GROUP_QUEUE_STARTED,
                    requestUserId,
                    Map.of(
                            "teamRoomId", teamRoomId,
                            "teamSize", teamSize.name(),
                            "status", outcome.snapshot().status()
                    )
            );
        }
        return outcome.snapshot();
    }

    private record StartOutcome(QueueSnapshot snapshot, boolean newlyQueued) {
    }

    private StartOutcome startMatchingUnderQueueLock(Long teamRoomId, Long requestUserId, GTeamSize teamSize) {
        lockQueue(teamSize);
        GTemporaryTeamRoom teamRoom = lockTeamRoomOfQueue(teamRoomId, teamSize);

        validateLeaderMembership(teamRoom, teamRoomId, requestUserId);
        if (teamRoom.getStatus() == GTemporaryTeamRoomStatus.QUEUE_WAITING) {
            return new StartOutcome(buildQueueSnapshot(teamRoom), false);
        }
        if (!teamRoom.getStatus().canEnterQueue()) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_STATE_INVALID);
        }
        List<GTemporaryTeamMember> members = temporaryTeamMemberRepository
                .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoomId);
        if (!teamRoom.isFull() || members.size() != teamRoom.getTeamSize().getValue()) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_NOT_FULL);
        }
        ensureNoBlockedPair(extractUserIds(members));
        // 시작 시 검증하고 실제 차감은 최종 채팅방 생성 트랜잭션에서 한다.
        for (GTemporaryTeamMember member : members) {
            validateUserTeamGender(member.getUserId(), teamRoom.getTeamGender());
            ensureUserHasEnoughGroupMatchTickets(findUserOrThrow(member.getUserId()),
                    requiredTicketsFor(teamRoom.getTeamSize()), "그룹매칭 시작 실패");
        }
        String queueToken = UUID.randomUUID().toString();

        // 대기열은 MySQL의 QUEUE_WAITING 행이다. 상태를 바꾸면 곧 대기열에 들어간 것이고,
        // 큐 락을 커밋까지 쥐고 있으므로 다음 요청은 이 변경이 커밋된 대기열을 본다.
        teamRoom.startQueue(requestUserId, queueToken);
        processQueueUntilStableUnderLock(teamSize);
        QueueSnapshot snapshot = buildQueueSnapshot(teamRoom);
        publishWaitingQueueSnapshots(teamSize);
        notifyMatchingStarted(teamRoom, requestUserId, queueToken, snapshot);
        return new StartOutcome(snapshot, true);
    }

    /**
     * 매칭 대기를 취소한다.
     */
    public GTemporaryTeamRoom leaveMatchingQueue(Long teamRoomId, Long requestUserId) {
        GTeamSize teamSize = prepareQueueLock(teamRoomId);
        return inQueueTransaction(() -> {
            lockQueue(teamSize);
            GTemporaryTeamRoom teamRoom = lockTeamRoomOfQueue(teamRoomId, teamSize);

            validateActiveMembership(teamRoomId, requestUserId);

            if (teamRoom.getStatus().canModifyMembers()) {
                return teamRoom;
            }
            String queueToken = teamRoom.getQueueToken();
            teamRoom.leaveQueue();

            matchingEventPublisher.publishStatus(teamRoomId, teamRoom.getStatus().name());
            publishWaitingQueueSnapshots(teamSize);
            notifyMatchingStopped(teamRoom, requestUserId, queueToken);
            return teamRoom;
        });
    }

    /**
     * 워커가 1초마다 호출한다. 대기열이 MySQL 하나라 맞출 Redis가 없고, 대기 팀의 큐 메타데이터만 복구한다.
     * 요청이 큐 락을 쥐고 있으면 기다리지 않고 건너뛴다(그 요청이 대기열을 처리한다).
     */
    public QueueReconcileResult reconcileQueue(GTeamSize teamSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }
        ensureQueueLockRow(teamSize);
        return inQueueTransaction(() -> tryLockQueue(teamSize)
                ? reconcileQueueUnderLock(teamSize)
                : QueueReconcileResult.lockBusy(teamSize));
    }

    public int processQueueUntilStable(GTeamSize teamSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }
        ensureQueueLockRow(teamSize);
        Integer matchedCount = inQueueTransaction(() -> {
            if (!tryLockQueue(teamSize)) {
                return 0;
            }
            int matched = processQueueUntilStableUnderLock(teamSize);
            if (matched > 0) {
                publishWaitingQueueSnapshots(teamSize);
            }
            return matched;
        });
        return matchedCount == null ? 0 : matchedCount;
    }

    /** 현재 팀의 큐 상태를 조회한다. */

    @Transactional
    public QueueSnapshot getQueueSnapshot(Long teamRoomId, Long requestUserId) {
        GTemporaryTeamRoom teamRoom = getTeamRoomForMemberAction(teamRoomId, requestUserId);
        QueueSnapshot snapshot = buildQueueSnapshot(teamRoom);

        if (teamRoom.getStatus() == GTemporaryTeamRoomStatus.QUEUE_WAITING && snapshot.position() < 0) {
            QueueReconcileResult reconcileResult = reconcileQueue(teamRoom.getTeamSize());
            if (reconcileResult.lockAcquired()) {
                return buildQueueSnapshot(teamRoom);
            }
        }

        return snapshot;
    }

    private QueueSnapshot buildQueueSnapshot(GTemporaryTeamRoom teamRoom) {
        Long teamRoomId = teamRoom.getId();

        if (teamRoom.getStatus() == GTemporaryTeamRoomStatus.MATCHED || teamRoom.getStatus() == GTemporaryTeamRoomStatus.CLOSED) {
            Optional<GFinalGroupChatRoom> finalRoomOpt = findLatestFinalRoomByTeamRoomId(teamRoomId);
            if (finalRoomOpt.isPresent()) {
                GFinalGroupChatRoom finalRoom = finalRoomOpt.get();
                return QueueSnapshot.matched(teamRoomId, finalRoom.getId(), finalRoom.getChatRoomId());
            }
            return QueueSnapshot.statusOnly(teamRoomId, teamRoom.getStatus().name());
        }

        if (teamRoom.getStatus() != GTemporaryTeamRoomStatus.QUEUE_WAITING) {
            return QueueSnapshot.statusOnly(teamRoomId, teamRoom.getStatus().name());
        }

        // 같은 인원/성별의 팀들이 상대 팀을 기다리는 순번.
        List<Long> queueRoomIds = temporaryTeamRoomRepository.findAllQueueWaitingRooms(teamRoom.getTeamSize())
                .stream()
                .filter(room -> room.getTeamGender() == teamRoom.getTeamGender())
                .map(GTemporaryTeamRoom::getId)
                .toList();
        int position = findQueuePosition(queueRoomIds, teamRoomId);
        int totalWaitingTeams = queueRoomIds.size();

        if (position < 0) {
            return new QueueSnapshot(teamRoomId, teamRoom.getStatus().name(), -1, -1, totalWaitingTeams, null, null);
        }

        return new QueueSnapshot(teamRoomId, teamRoom.getStatus().name(), position + 1, position, totalWaitingTeams, null, null);
    }

    /**
     * 매칭 큐를 한 번 처리한다.
     * - MySQL 대기 순서(queuedAt, id)대로 후보 팀을 읽는다.
     * - 큐 락을 잡지 못하면(다른 요청이 처리 중) 건너뛴다.
     */
    public MatchSuccessResult processQueue(GTeamSize teamSize, int scanSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }
        ensureQueueLockRow(teamSize);
        return inQueueTransaction(() -> {
            if (!tryLockQueue(teamSize)) {
                return null;
            }
            MatchSuccessResult result = processQueueUnderLock(teamSize, scanSize);
            if (result != null) {
                publishWaitingQueueSnapshots(teamSize);
            }
            return result;
        });
    }

    private int processQueueUntilStableUnderLock(GTeamSize teamSize) {
        int matchedCount = 0;

        while (true) {
            MatchSuccessResult matchResult = processQueueUnderLock(teamSize, FULL_QUEUE_SCAN);
            if (matchResult == null) {
                return matchedCount;
            }
            matchedCount++;
        }
    }

    private MatchSuccessResult processQueueUnderLock(GTeamSize teamSize, int scanSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }

        // 큐 락을 쥔 상태라 대기 목록이 바뀌지 않는다. 대기 순서대로 ID를 읽고,
        // 행은 PK 순서로 잠근 뒤(모든 경로가 같은 순서) 대기 순서대로 짝을 찾는다.
        List<Long> orderedRoomIds = temporaryTeamRoomRepository.findQueueWaitingRoomIds(teamSize);
        if (scanSize > 0 && orderedRoomIds.size() > scanSize) {
            orderedRoomIds = orderedRoomIds.subList(0, scanSize);
        }
        Map<Long, GTemporaryTeamRoom> lockedRooms = new HashMap<>();
        for (Long roomId : orderedRoomIds.stream().sorted().toList()) {
            temporaryTeamRoomRepository.findByIdForUpdate(roomId).ifPresent(room -> lockedRooms.put(roomId, room));
        }
        List<GTemporaryTeamRoom> queueCandidates = new ArrayList<>();
        for (Long roomId : orderedRoomIds) {
            GTemporaryTeamRoom room = lockedRooms.get(roomId);
            if (room != null && room.getStatus() == GTemporaryTeamRoomStatus.QUEUE_WAITING) {
                queueCandidates.add(room);
            }
        }

        if (queueCandidates.size() < 2) {
            return null;
        }

        for (int i = 0; i < queueCandidates.size(); i++) {
            GTemporaryTeamRoom first = queueCandidates.get(i);
            for (int j = i + 1; j < queueCandidates.size(); j++) {
                GTemporaryTeamRoom second = queueCandidates.get(j);
                if (!first.canMatchWith(second)) {
                    continue;
                }
                List<Long> candidateMemberIds = new ArrayList<>(extractUserIds(temporaryTeamMemberRepository
                        .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(first.getId())));
                candidateMemberIds.addAll(extractUserIds(temporaryTeamMemberRepository
                        .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(second.getId())));
                if (hasBlockedPair(candidateMemberIds)) {
                    continue;
                }
                MatchSuccessResult result = completeMatch(first, second);
                if (result != null) {
                    return result;
                }
                // 이미 짝지어진 기록이 있는 쌍은 건너뛰고 다음 후보를 본다.
                // (예전에는 Redis에서 두 팀을 빼서 넘어갔지만, 이제 대기열은 MySQL 상태 그대로다.)
            }
        }

        return null;
    }

    /**
     * 팀원이 임시 팀방에서 나간다.
     * - 방장은 leave 대신 cancel 을 사용한다.
     */
    @Transactional
    public GTemporaryTeamRoom leaveTeamRoom(Long teamRoomId, Long userId) {
        GTemporaryTeamRoom teamRoom = temporaryTeamRoomRepository.findByIdForUpdate(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));

        GTemporaryTeamMember member = temporaryTeamMemberRepository.findByTeamRoomIdAndUserId(teamRoomId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_MEMBER_NOT_FOUND));

        if (!member.isActiveMember()) {
            // idempotent leave: already-left member should not fail retry calls.
            return teamRoom;
        }
        if (member.isLeader()) {
            throw new BusinessException(ErrorCode.LEADER_CANNOT_LEAVE);
        }

        User user = findUserOrThrow(userId);
        if (!teamRoom.getStatus().canModifyMembers()) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_STATE_INVALID,
                    "매칭 대기를 먼저 중지한 후 팀에서 나갈 수 있습니다. 매칭 완료 후에는 나갈 수 없습니다.");
        }
        member.markLeft();
        teamRoom.removeMember();

        notifyTeamMemberLeft(teamRoom, userId, user.getNickname());
        matchingEventPublisher.publishStatus(teamRoomId, teamRoom.getStatus().name());
        analyticsService.trackServerEvent(
                AnalyticsEventType.TEAM_ROOM_LEFT,
                userId,
                Map.of(
                        "teamRoomId", teamRoomId,
                        "memberCount", teamRoom.getCurrentMemberCount()
                )
        );

        return teamRoom;
    }

    /**
     * 방장이 팀방 자체를 해산한다.
     */
    public GTemporaryTeamRoom cancelTeamRoom(Long teamRoomId, Long requestUserId) {
        GTeamSize teamSize = prepareQueueLock(teamRoomId);
        return inQueueTransaction(() -> {
            // 대기 중인 팀을 해산하면 대기열이 바뀌므로, 시작이나 중지와 같은 순서(큐 락 → 팀 행)로 잠근다.
            lockQueue(teamSize);
            GTemporaryTeamRoom teamRoom = lockTeamRoomOfQueue(teamRoomId, teamSize);

            validateActiveMembership(teamRoomId, requestUserId);

            User leader = findUserOrThrow(requestUserId);
            boolean wasQueueWaiting = teamRoom.getStatus() == GTemporaryTeamRoomStatus.QUEUE_WAITING;
            teamRoom.cancel(requestUserId);
            matchingEventPublisher.publishStatus(teamRoomId, teamRoom.getStatus().name());

            List<GTemporaryTeamMember> activeMembers = temporaryTeamMemberRepository
                    .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoomId);
            notifyTeamRoomCancelled(teamRoom, activeMembers, requestUserId, leader.getNickname());
            markMembersLeft(activeMembers);
            if (wasQueueWaiting) {
                publishWaitingQueueSnapshots(teamSize);
            }

            return teamRoom;
        });
    }

    /** 내가 현재 참여 중인 활성 임시 팀방을 조회한다. */

    @Transactional(readOnly = true)
    public Optional<GTemporaryTeamRoom> findMyActiveTeamRoom(Long userId) {
        List<GTemporaryTeamRoom> rooms = temporaryTeamRoomRepository.findActiveRoomsByUserId(userId, ACTIVE_ROOM_STATUSES);
        return rooms.stream().findFirst();
    }

    @Transactional(readOnly = true)
    public Optional<GFinalGroupChatRoom> findMyActiveFinalRoom(Long userId) {
        List<GFinalGroupChatRoom> finalRooms = finalGroupChatRoomRepository.findActiveRoomsByUserId(userId);
        return finalRooms.stream().findFirst();
    }

    /** 특정 임시 팀방에 연결된 활성 최종 그룹 채팅방을 조회한다. */

    @Transactional(readOnly = true)
    public Optional<GFinalGroupChatRoom> findActiveFinalRoom(Long teamRoomId, Long requestUserId) {
        validateActiveMembershipOrClosedRoomAccess(teamRoomId, requestUserId);
        return findLatestFinalRoomByTeamRoomId(teamRoomId);
    }

    private GTemporaryTeamRoom joinTeamRoomInternal(GTemporaryTeamRoom teamRoom, Long userId) {
        User user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new AuthException(AuthErrorCode.USER_NOT_FOUND));
        if (temporaryTeamMemberRepository.existsByTeamRoomIdAndUserIdAndLeftAtIsNull(teamRoom.getId(), userId)) {
            return teamRoom;
        }
        ensureUserHasNoActiveTeamRoom(userId);

        if (Objects.equals(teamRoom.getLeaderId(), userId)) {
            throw new BusinessException(ErrorCode.LEADER_CANNOT_REJOIN);
        }
        if (teamRoom.getStatus().isTerminal()) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_TERMINATED);
        }
        if (!teamRoom.getStatus().canModifyMembers()) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_JOIN_NOT_ALLOWED);
        }
        if (teamRoom.isFull()) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_FULL);
        }
        validateUserTeamGender(userId, teamRoom.getTeamGender());
        List<Long> currentMemberIds = extractUserIds(temporaryTeamMemberRepository
                .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoom.getId()));
        if (userBlockPolicyService.findAnyBlockedCounterpart(userId, currentMemberIds).isPresent()) {
            throw new BusinessException(ErrorCode.USER_BLOCKED_INTERACTION);
        }

        Optional<GTemporaryTeamMember> existingMember = temporaryTeamMemberRepository.findByTeamRoomIdAndUserId(teamRoom.getId(), userId);
        if (existingMember.isPresent()) {
            GTemporaryTeamMember member = existingMember.get();
            if (member.isActiveMember()) {
                throw new BusinessException(ErrorCode.ALREADY_TEAM_MEMBER);
            }
            if (member.wasExpelled()) {
                throw new BusinessException(ErrorCode.TEAM_ROOM_JOIN_NOT_ALLOWED, "추방된 임시방에는 다시 입장할 수 없습니다.");
            }
        }

        teamRoom.addMember();
        if (existingMember.isPresent()) {
            existingMember.get().rejoin();
        } else {
            temporaryTeamMemberRepository.save(GTemporaryTeamMember.create(teamRoom.getId(), userId, false));
        }

        notifyTeamMemberJoined(teamRoom, userId, user.getNickname());
        matchingEventPublisher.publishStatus(teamRoom.getId(), teamRoom.getStatus().name());
        analyticsService.trackServerEvent(
                AnalyticsEventType.TEAM_ROOM_JOINED,
                userId,
                Map.of(
                        "teamRoomId", teamRoom.getId(),
                        "memberCount", teamRoom.getCurrentMemberCount(),
                        "status", teamRoom.getStatus().name()
                )
        );

        return teamRoom;
    }

    private MatchSuccessResult completeMatch(GTemporaryTeamRoom first, GTemporaryTeamRoom second) {
        if (matchResultRepository.existsByTeamPairAndStatuses(first.getId(), second.getId(), ACTIVE_MATCH_STATUSES)
                || finalGroupChatRoomRepository.findByTeamPair(first.getId(), second.getId()).isPresent()) {
            return null;
        }

        List<GTemporaryTeamMember> firstMembers = temporaryTeamMemberRepository.findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(first.getId());
        List<GTemporaryTeamMember> secondMembers = temporaryTeamMemberRepository.findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(second.getId());

        validateReadyToFinalize(first, firstMembers);
        validateReadyToFinalize(second, secondMembers);

        first.markMatched();
        second.markMatched();

        GMatchResult matchResult = matchResultRepository.findByTeamPair(first.getId(), second.getId())
                .map(cancelled -> {
                    cancelled.retryCancelledMatch();
                    return cancelled;
                })
                .orElseGet(() -> matchResultRepository.save(GMatchResult.create(first.getId(), second.getId())));

        if (shouldDelayMatchFinalization()) {
            return new MatchSuccessResult(
                    matchResult.getId(),
                    null,
                    null,
                    first.getId(),
                    second.getId()
            );
        }

        LinkedHashSet<Long> finalMemberIds = new LinkedHashSet<>();
        finalMemberIds.addAll(extractUserIds(firstMembers));
        finalMemberIds.addAll(extractUserIds(secondMembers));

        List<User> ticketUsers = lockAndValidateGroupMatchTickets(first.getTeamSize(), finalMemberIds);
        ensureNoBlockedPair(finalMemberIds);
        ChatRoom finalChatRoom = chatService.createGroupRoomWithMembers(
                buildFinalRoomName(first.getTeamSize()),
                finalMemberIds
        );

        GFinalGroupChatRoom finalGroupChatRoom = finalGroupChatRoomRepository.save(
                GFinalGroupChatRoom.create(
                        finalChatRoom.getId(),
                        first.getId(),
                        second.getId(),
                        matchResult.getId(),
                        first.getTeamSize()
                )
        );

        consumeGroupMatchTicketsAfterFinalRoomCreated(first.getTeamSize(), ticketUsers, matchResult.getId());
        matchResult.completeFinalRoomCreation(finalGroupChatRoom.getId());
        QueueSnapshot firstMatchedSnapshot = QueueSnapshot.matched(first.getId(), finalGroupChatRoom.getId(), finalChatRoom.getId());
        QueueSnapshot secondMatchedSnapshot = QueueSnapshot.matched(second.getId(), finalGroupChatRoom.getId(), finalChatRoom.getId());
        matchingEventPublisher.publishMatched(firstMatchedSnapshot);
        matchingEventPublisher.publishMatched(secondMatchedSnapshot);
        notifyGroupMatched(finalMemberIds, first.getId(), second.getId(), finalGroupChatRoom.getId(), finalChatRoom.getId());

        publishFinalGroupChatSystemMessages(first, second, finalChatRoom.getId());

        markMembersLeft(firstMembers);
        markMembersLeft(secondMembers);

        first.closeAfterFinalRoomCreated();
        second.closeAfterFinalRoomCreated();

        analyticsService.trackServerEvent(
                AnalyticsEventType.GROUP_MATCH_COMPLETED,
                first.getLeaderId(),
                Map.of(
                        "firstTeamRoomId", first.getId(),
                        "secondTeamRoomId", second.getId(),
                        "finalGroupRoomId", finalGroupChatRoom.getId(),
                        "finalChatRoomId", finalChatRoom.getId()
                )
        );

        return new MatchSuccessResult(
                matchResult.getId(),
                finalGroupChatRoom.getId(),
                finalChatRoom.getId(),
                first.getId(),
                second.getId()
        );
    }

    private void notifyTeamMemberJoined(GTemporaryTeamRoom teamRoom, Long joinedUserId, String joinedNickname) {
        List<Long> recipientIds = temporaryTeamMemberRepository.findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoom.getId())
                .stream()
                .map(GTemporaryTeamMember::getUserId)
                .filter(id -> !Objects.equals(id, joinedUserId))
                .distinct()
                .toList();
        if (recipientIds.isEmpty()) {
            return;
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("teamRoomId", teamRoom.getId());
        payload.put("joinedUserId", joinedUserId);
        payload.put("joinedNickname", joinedNickname);
        payload.put("currentMemberCount", teamRoom.getCurrentMemberCount());
        payload.put("full", teamRoom.isFull());

        for (Long recipientId : recipientIds) {
            sendGroupNotification(
                    recipientId,
                    NotificationType.TEAM_MEMBER_JOINED,
                    "팀원 합류",
                    joinedNickname + "님이 팀에 합류했어요." + (teamRoom.isFull() ? " 모두 모였으니 방장이 매칭을 시작할 수 있어요." : ""),
                    teamRoomDeeplink(teamRoom.getId()),
                    joinedUserId,
                    payload.toString(),
                    null,
                    true
            );
        }
    }

    private void notifyMatchingStarted(
            GTemporaryTeamRoom teamRoom,
            Long startedByUserId,
            String queueToken,
            QueueSnapshot snapshot
    ) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("teamRoomId", teamRoom.getId());
        payload.put("startedByUserId", startedByUserId);
        payload.put("status", snapshot.status());
        payload.put("position", snapshot.position());
        payload.put("aheadCount", snapshot.aheadCount());
        payload.put("totalWaitingTeams", snapshot.totalWaitingTeams());

        String dedupeKey = buildGroupMatchingDedupeKey(
                "queue-started",
                teamRoom.getId(),
                queueToken
        );

        for (GTemporaryTeamMember member : temporaryTeamMemberRepository
                .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoom.getId())) {
            if (Objects.equals(member.getUserId(), startedByUserId)) {
                continue;
            }
            sendGroupNotification(
                    member.getUserId(),
                    NotificationType.TEAM_MATCHING_STARTED,
                    "매칭 대기 시작",
                    "방장이 그룹매칭을 시작했어요.",
                    teamRoomDeeplink(teamRoom.getId()),
                    startedByUserId,
                    payload.toString(),
                    dedupeKey,
                    true
            );
        }
    }

    private void notifyMatchingStopped(GTemporaryTeamRoom teamRoom, Long actorId, String queueToken) {
        User actor = findUserOrThrow(actorId);
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("teamRoomId", teamRoom.getId());
        payload.put("stoppedByUserId", actorId);
        payload.put("status", teamRoom.getStatus().name());
        for (GTemporaryTeamMember member : temporaryTeamMemberRepository
                .findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoom.getId())) {
            if (Objects.equals(member.getUserId(), actorId)) continue;
            sendGroupNotification(member.getUserId(), NotificationType.TEAM_MATCHING_STOPPED,
                    "매칭 대기 중지", actor.getNickname() + "님이 매칭 대기를 중지했어요. 팀은 유지됩니다.",
                    teamRoomDeeplink(teamRoom.getId()), actorId, payload.toString(),
                    buildGroupMatchingDedupeKey("queue-stopped", teamRoom.getId(), queueToken), true);
        }
    }

    private void notifyTeamMemberLeft(GTemporaryTeamRoom teamRoom, Long leftUserId, String leftNickname) {
        List<Long> recipientIds = temporaryTeamMemberRepository.findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(teamRoom.getId())
                .stream()
                .map(GTemporaryTeamMember::getUserId)
                .filter(id -> !Objects.equals(id, leftUserId))
                .distinct()
                .toList();
        if (recipientIds.isEmpty()) {
            return;
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("teamRoomId", teamRoom.getId());
        payload.put("leftUserId", leftUserId);
        payload.put("leftNickname", leftNickname);
        payload.put("currentMemberCount", teamRoom.getCurrentMemberCount());

        for (Long recipientId : recipientIds) {
            sendGroupNotification(
                    recipientId,
                    NotificationType.TEAM_MEMBER_LEFT,
                    "팀원 이탈",
                    leftNickname + "님이 팀에서 나갔어요.",
                    teamRoomDeeplink(teamRoom.getId()),
                    leftUserId,
                    payload.toString(),
                    null,
                    true
            );
        }
    }

    private void notifyTeamRoomCancelled(
            GTemporaryTeamRoom teamRoom,
            List<GTemporaryTeamMember> activeMembers,
            Long cancelledByUserId,
            String cancelledByNickname
    ) {
        if (activeMembers == null || activeMembers.isEmpty()) {
            return;
        }

        List<Long> recipientIds = activeMembers.stream()
                .map(GTemporaryTeamMember::getUserId)
                .filter(id -> !Objects.equals(id, cancelledByUserId))
                .distinct()
                .toList();
        if (recipientIds.isEmpty()) {
            return;
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("teamRoomId", teamRoom.getId());
        payload.put("cancelledByUserId", cancelledByUserId);

        String dedupeKey = buildGroupMatchingDedupeKey(
                "team-room-cancelled",
                teamRoom.getId(),
                teamRoom.getCancelledAt() != null ? teamRoom.getCancelledAt() : LocalDateTime.now()
        );

        for (Long recipientId : recipientIds) {
            sendGroupNotification(
                    recipientId,
                    NotificationType.TEAM_ROOM_CANCELLED,
                    "팀 방이 해산됐어요",
                    cancelledByNickname + "님이 팀 방을 해산했어요.",
                    "airconnect://matching/team-rooms",
                    cancelledByUserId,
                    payload.toString(),
                    dedupeKey,
                    true
            );
        }
    }

    private void notifyGroupMatched(
            Collection<Long> userIds,
            Long firstTeamRoomId,
            Long secondTeamRoomId,
            Long finalGroupRoomId,
            Long finalChatRoomId
    ) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }

        String dedupeKey = "group-matched:" + finalGroupRoomId;
        for (Long recipientId : new LinkedHashSet<>(userIds)) {
            if (recipientId == null) {
                continue;
            }

            ObjectNode payload = objectMapper.createObjectNode();
            payload.put("team1RoomId", firstTeamRoomId);
            payload.put("team2RoomId", secondTeamRoomId);
            payload.put("finalGroupRoomId", finalGroupRoomId);
            payload.put("finalChatRoomId", finalChatRoomId);
            payload.put("memberCount", userIds.size());

            sendGroupNotification(
                    recipientId,
                    NotificationType.GROUP_MATCHED,
                    "그룹 매칭 성사",
                    "상대 팀과 매칭됐어요. 최종 그룹 채팅방으로 이동해보세요.",
                    "airconnect://group-chat/final/" + finalGroupRoomId,
                    null,
                    payload.toString(),
                    dedupeKey,
                    true
            );
        }
    }

    private void sendGroupNotification(
            Long recipientUserId,
            NotificationType type,
            String title,
            String body,
            String deeplink,
            Long actorUserId,
            String payloadJson,
            String dedupeKey,
            boolean enqueuePush
    ) {
        if (recipientUserId == null) {
            return;
        }
        try {
            NotificationService.CreateCommand command = new NotificationService.CreateCommand(
                    recipientUserId,
                    type,
                    title,
                    body,
                    deeplink,
                    actorUserId,
                    null,
                    payloadJson,
                    dedupeKey
            );

            if (enqueuePush) {
                notificationService.createAndEnqueue(command);
                return;
            }
            notificationService.create(command);
        } catch (Exception e) {
            log.error("과팅 알림 발송에 실패했습니다. type={}, recipientUserId={}", type, recipientUserId, e);
        }
    }

    private String buildGroupMatchingDedupeKey(String action, Long teamRoomId, Object discriminator) {
        return "group-matching:" + action + ":" + teamRoomId + ":" + String.valueOf(discriminator);
    }

    private String teamRoomDeeplink(Long teamRoomId) {
        return "airconnect://matching/team-rooms/" + teamRoomId;
    }

    private void validateReadyToFinalize(GTemporaryTeamRoom room, List<GTemporaryTeamMember> members) {
        if (room.getStatus() != GTemporaryTeamRoomStatus.QUEUE_WAITING) {
            throw new BusinessException(ErrorCode.QUEUE_WAITING_REQUIRED);
        }
        if (members.size() != room.getTeamSize().getValue()) {
            throw new BusinessException(ErrorCode.TEAM_MEMBER_COUNT_MISMATCH);
        }
    }

    private void validateActiveMembership(Long teamRoomId, Long userId) {
        boolean isActiveMember = temporaryTeamMemberRepository.existsByTeamRoomIdAndUserIdAndLeftAtIsNull(teamRoomId, userId);
        if (!isActiveMember) {
            throw new BusinessException(ErrorCode.TEAM_MEMBER_FORBIDDEN);
        }
    }

    /**
     * 매칭된 두 팀을 확정한다(최종 채팅방 생성, 티켓 차감). 워커가 1초마다 호출한다.
     * 확정도 팀 행을 잠그므로 대기열 경로와 같은 순서(인원별 큐 락 → 매칭 결과 → 팀 행)로 잠근다.
     * 큐 락 없이 팀 행부터 잡으면, 그 팀에 들어온 중지나 재시작 요청(큐 락을 쥔 채 팀 행을 기다림)과 엇갈린다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int finalizePendingMatches() {
        LocalDateTime threshold = LocalDateTime.now().minus(MATCH_FINALIZATION_DELAY);
        List<Long> matchedResultIds = matchResultRepository.findPendingFinalizationIds(threshold);
        TransactionTemplate finalization = new TransactionTemplate(transactionManager);
        finalization.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        int finalizedCount = 0;

        for (Long matchResultId : matchedResultIds) {
            try {
                // 팀 인원은 트랜잭션 밖에서 읽는다(prepareQueueLock과 같은 이유: 스냅샷이 큐 락 뒤에 잡히게).
                GTeamSize teamSize = findTeamSizeOfMatchResult(matchResultId);
                if (teamSize == null) {
                    continue;
                }
                ensureQueueLockRow(teamSize);
                // Catch outside this boundary: a failed result rolls back its room,
                // memberships, balances and history without affecting other results.
                CompletedMatch completed = finalization.execute(status -> {
                    lockQueue(teamSize);
                    return finalizeMatchedResult(matchResultId);
                });
                if (completed != null) {
                    finalizedCount++;
                    // 확정 트랜잭션이 커밋되어 락과 연결을 모두 돌려준 뒤에 남긴다.
                    trackCommitted(
                            AnalyticsEventType.GROUP_MATCH_COMPLETED,
                            completed.leaderId(),
                            Map.of(
                                    "firstTeamRoomId", completed.firstTeamRoomId(),
                                    "secondTeamRoomId", completed.secondTeamRoomId(),
                                    "finalGroupRoomId", completed.finalGroupRoomId(),
                                    "finalChatRoomId", completed.finalChatRoomId()
                            )
                    );
                }
            } catch (RuntimeException e) {
                log.error("Failed to finalize delayed group match. matchResultId={}", matchResultId, e);
            }
        }

        return finalizedCount;
    }

    private record CompletedMatch(
            Long leaderId,
            Long firstTeamRoomId,
            Long secondTeamRoomId,
            Long finalGroupRoomId,
            Long finalChatRoomId
    ) {
    }

    private GTeamSize findTeamSizeOfMatchResult(Long matchResultId) {
        return matchResultRepository.findById(matchResultId)
                .flatMap(result -> temporaryTeamRoomRepository.findTeamSizeById(result.getTeam1RoomId()))
                .orElse(null);
    }

    private CompletedMatch finalizeMatchedResult(Long matchResultId) {
        GMatchResult matchResult = matchResultRepository.findByIdForUpdate(matchResultId)
                .orElse(null);
        if (matchResult == null || matchResult.getStatus() != GMatchResultStatus.MATCHED) {
            return null;
        }

        LocalDateTime threshold = LocalDateTime.now().minus(MATCH_FINALIZATION_DELAY);
        if (matchResult.getMatchedAt() == null || matchResult.getMatchedAt().isAfter(threshold)) {
            return null;
        }

        GTemporaryTeamRoom first = temporaryTeamRoomRepository.findByIdForUpdate(matchResult.getTeam1RoomId())
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));
        GTemporaryTeamRoom second = temporaryTeamRoomRepository.findByIdForUpdate(matchResult.getTeam2RoomId())
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));

        if (first.getStatus() != GTemporaryTeamRoomStatus.MATCHED || second.getStatus() != GTemporaryTeamRoomStatus.MATCHED) {
            log.warn(
                    "Skipping delayed group match finalization because room status changed. matchResultId={}, firstStatus={}, secondStatus={}",
                    matchResultId,
                    first.getStatus(),
                    second.getStatus()
            );
            return null;
        }

        List<GTemporaryTeamMember> firstMembers = temporaryTeamMemberRepository.findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(first.getId());
        List<GTemporaryTeamMember> secondMembers = temporaryTeamMemberRepository.findByTeamRoomIdAndLeftAtIsNullOrderByJoinedAtAsc(second.getId());
        validateMatchedMembersForFinalization(first, firstMembers);
        validateMatchedMembersForFinalization(second, secondMembers);

        LinkedHashSet<Long> finalMemberIds = new LinkedHashSet<>();
        finalMemberIds.addAll(extractUserIds(firstMembers));
        finalMemberIds.addAll(extractUserIds(secondMembers));

        List<User> ticketUsers = lockAndValidateGroupMatchTickets(first.getTeamSize(), finalMemberIds);
        if (hasBlockedPair(finalMemberIds)) {
            // A block may be created between pairing and the delayed room creation.
            // Keep each team intact, without charging or creating a shared chat room.
            matchResult.cancel();
            first.reopenAfterCancelledMatch();
            second.reopenAfterCancelledMatch();
            matchingEventPublisher.publishStatus(first.getId(), first.getDisplayStatus().name());
            matchingEventPublisher.publishStatus(second.getId(), second.getDisplayStatus().name());
            return null;
        }
        ChatRoom finalChatRoom = chatService.createGroupRoomWithMembers(
                buildFinalRoomName(first.getTeamSize()),
                finalMemberIds
        );

        GFinalGroupChatRoom finalGroupChatRoom = finalGroupChatRoomRepository.save(
                GFinalGroupChatRoom.create(
                        finalChatRoom.getId(),
                        first.getId(),
                        second.getId(),
                        matchResult.getId(),
                        first.getTeamSize()
                )
        );

        consumeGroupMatchTicketsAfterFinalRoomCreated(first.getTeamSize(), ticketUsers, matchResult.getId());
        matchResult.completeFinalRoomCreation(finalGroupChatRoom.getId());

        QueueSnapshot firstMatchedSnapshot = QueueSnapshot.matched(first.getId(), finalGroupChatRoom.getId(), finalChatRoom.getId());
        QueueSnapshot secondMatchedSnapshot = QueueSnapshot.matched(second.getId(), finalGroupChatRoom.getId(), finalChatRoom.getId());
        matchingEventPublisher.publishMatched(firstMatchedSnapshot);
        matchingEventPublisher.publishMatched(secondMatchedSnapshot);
        notifyGroupMatched(finalMemberIds, first.getId(), second.getId(), finalGroupChatRoom.getId(), finalChatRoom.getId());

        publishFinalGroupChatSystemMessages(first, second, finalChatRoom.getId());

        markMembersLeft(firstMembers);
        markMembersLeft(secondMembers);

        first.closeAfterFinalRoomCreated();
        second.closeAfterFinalRoomCreated();

        // 분석 이벤트는 커밋 뒤에 남긴다(finalizePendingMatches). 여기서 남기면 팀 행 락을 쥔 채 연결을 하나 더 빌린다.
        return new CompletedMatch(
                first.getLeaderId(),
                first.getId(),
                second.getId(),
                finalGroupChatRoom.getId(),
                finalChatRoom.getId()
        );
    }

    /**
     * 커밋이 끝난 매칭 작업의 분석 이벤트. 분석 기록에 실패해도(연결을 못 빌리는 등) 이미 커밋된 결과를 500으로 바꾸지 않는다.
     */
    private void trackCommitted(AnalyticsEventType eventType, Long userId, Map<String, Object> payload) {
        try {
            analyticsService.trackServerEvent(eventType, userId, payload);
        } catch (RuntimeException e) {
            log.warn("커밋된 매칭 작업의 분석 이벤트를 남기지 못했습니다. type={}, userId={}", eventType, userId, e);
        }
    }

    private boolean shouldDelayMatchFinalization() {
        return MATCH_FINALIZATION_DELAY != null && !MATCH_FINALIZATION_DELAY.isNegative();
    }

    private void publishFinalGroupChatSystemMessages(
            GTemporaryTeamRoom first,
            GTemporaryTeamRoom second,
            Long finalChatRoomId
    ) {
        chatService.publishEnterMessage(
                finalChatRoomId,
                first.getLeaderId(),
                MATCH_COMPLETED_FINAL_CHAT_CREATED_MESSAGE
        );
    }

    private void validateMatchedMembersForFinalization(GTemporaryTeamRoom room, List<GTemporaryTeamMember> members) {
        if (room.getStatus() != GTemporaryTeamRoomStatus.MATCHED) {
            throw new BusinessException(ErrorCode.MATCH_RESULT_STATE_INVALID);
        }
        if (members.size() != room.getTeamSize().getValue()) {
            throw new BusinessException(ErrorCode.TEAM_MEMBER_COUNT_MISMATCH);
        }
    }

    private void validateLeaderMembership(GTemporaryTeamRoom teamRoom, Long teamRoomId, Long userId) {
        validateActiveMembership(teamRoomId, userId);
        if (!teamRoom.isLeader(userId)) {
            throw new BusinessException(ErrorCode.LEADER_ONLY_ACTION);
        }
    }

    private boolean hasBlockedPair(Collection<Long> userIds) {
        for (Long userId : userIds) {
            if (userBlockPolicyService.findAnyBlockedCounterpart(userId, userIds).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private void ensureNoBlockedPair(Collection<Long> userIds) {
        if (hasBlockedPair(userIds)) {
            throw new BusinessException(ErrorCode.USER_BLOCKED_INTERACTION);
        }
    }

    @Transactional(readOnly = true)
    public boolean canSubscribeTeamRoom(Long teamRoomId, Long userId) {
        boolean activeMember = temporaryTeamMemberRepository.existsByTeamRoomIdAndUserIdAndLeftAtIsNull(teamRoomId, userId);
        if (activeMember) {
            return true;
        }

        Optional<GTemporaryTeamMember> memberOpt = temporaryTeamMemberRepository.findByTeamRoomIdAndUserId(teamRoomId, userId);
        if (memberOpt.isEmpty()) {
            return false;
        }
        if (memberOpt.get().wasExpelled()) {
            return false;
        }

        Optional<GTemporaryTeamRoom> roomOpt = temporaryTeamRoomRepository.findById(teamRoomId);
        if (roomOpt.isEmpty()) {
            return false;
        }

        GTemporaryTeamRoomStatus status = roomOpt.get().getStatus();
        return status == GTemporaryTeamRoomStatus.CLOSED && isFinalRoomParticipant(teamRoomId, userId);
    }

    private void validateActiveMembershipOrClosedRoomAccess(Long teamRoomId, Long userId) {
        boolean currentActiveMember = temporaryTeamMemberRepository.existsByTeamRoomIdAndUserIdAndLeftAtIsNull(teamRoomId, userId);
        if (currentActiveMember) {
            return;
        }

        GTemporaryTeamMember member = temporaryTeamMemberRepository.findByTeamRoomIdAndUserId(teamRoomId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_ACCESS_FORBIDDEN));

        if (member.getLeftAt() == null) {
            return;
        }

        GTemporaryTeamRoom room = temporaryTeamRoomRepository.findById(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));

        if (member.wasExpelled() || room.getStatus() != GTemporaryTeamRoomStatus.CLOSED
                || !isFinalRoomParticipant(teamRoomId, userId)) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_ACCESS_FORBIDDEN);
        }
    }

    private boolean isFinalRoomParticipant(Long teamRoomId, Long userId) {
        return finalGroupChatRoomRepository.findActiveRoomsByUserId(userId).stream()
                .anyMatch(room -> Objects.equals(room.getTeam1RoomId(), teamRoomId)
                        || Objects.equals(room.getTeam2RoomId(), teamRoomId));
    }

    private GTemporaryTeamRoom getTeamRoomForMemberAction(Long teamRoomId, Long userId) {
        GTemporaryTeamRoom teamRoom = temporaryTeamRoomRepository.findByIdForUpdate(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));
        validateActiveMembership(teamRoomId, userId);
        return teamRoom;
    }

    private void ensureUserHasNoActiveTeamRoom(Long userId) {
        List<GTemporaryTeamRoom> activeRooms = temporaryTeamRoomRepository.findActiveRoomsByUserIdForUpdate(userId, ACTIVE_ROOM_STATUSES);
        if (!activeRooms.isEmpty()) {
            throw new BusinessException(ErrorCode.ACTIVE_TEAM_ROOM_EXISTS);
        }
    }

    private List<Long> extractUserIds(Collection<GTemporaryTeamMember> members) {
        return members.stream()
                .map(GTemporaryTeamMember::getUserId)
                .collect(Collectors.toList());
    }

    private void markMembersLeft(Collection<GTemporaryTeamMember> members) {
        for (GTemporaryTeamMember member : members) {
            if (member.isActiveMember()) {
                member.markLeft();
            }
        }
    }

    private Optional<GFinalGroupChatRoom> findLatestFinalRoomByTeamRoomId(Long teamRoomId) {
        List<GFinalGroupChatRoom> finalRooms = finalGroupChatRoomRepository.findActiveRoomsByTeamRoomId(teamRoomId);
        if (!finalRooms.isEmpty()) {
            return finalRooms.stream().findFirst();
        }

        List<GMatchResult> matchResults = matchResultRepository.findByTeamRoomIdAndStatuses(
                teamRoomId,
                ACTIVE_MATCH_STATUSES
        );

        for (GMatchResult matchResult : matchResults) {
            if (matchResult.getFinalGroupChatRoomId() == null) {
                continue;
            }
            Optional<GFinalGroupChatRoom> finalRoom = finalGroupChatRoomRepository.findById(matchResult.getFinalGroupChatRoomId());
            if (finalRoom.isPresent()) {
                return finalRoom;
            }
        }
        return Optional.empty();
    }

    private User findUserOrThrow(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new AuthException(AuthErrorCode.USER_NOT_FOUND));
    }

    private User findUserWithProfileOrThrow(Long userId) {
        return userRepository.findAllByIdWithProfile(List.of(userId)).stream()
                .findFirst()
                .orElseThrow(() -> new AuthException(AuthErrorCode.USER_NOT_FOUND));
    }

    private MatchingCandidateResponse toMatchingCandidateResponse(User user) {
        UserProfile profile = user.getUserProfile();
        UserProfileResponse profileResponse = profile != null ? UserProfileResponse.from(profile, imageUrlBase) : null;

        Integer studentNum = univ.airconnect.user.domain.AdmissionYear.from(user.getStudentNum());
        return MatchingCandidateResponse.builder()
                .userId(user.getId())
                .nickname(user.getNickname())
                .deptName(user.getDeptName())
                .profileImage(profile != null ? toFullImageUrl(profile.getProfileImagePath()) : null)
                .gender(profile != null ? profile.getGender() : null)
                .studentNum(studentNum)
                .onboardingStatus(user.getOnboardingStatus())
                .emailVerified(user.hasVerifiedSchoolEmail())
                .profileExists(profile != null)
                .profileImageUploaded(profile != null && profile.getProfileImagePath() != null
                        && !profile.getProfileImagePath().isBlank())
                .age(profile != null ? profile.getAge() : null)
                .profile(profileResponse)
                .build();
    }

    private String toFullImageUrl(String profileImagePath) {
        if (profileImagePath == null || profileImagePath.isBlank()) {
            return null;
        }
        if (profileImagePath.startsWith("http://") || profileImagePath.startsWith("https://")) {
            return profileImagePath;
        }
        return imageUrlBase + "/" + profileImagePath;
    }

    private void validateUserTeamGender(Long userId, GTeamGender teamGender) {
        if (teamGender == null) {
            throw new BusinessException(ErrorCode.TEAM_GENDER_REQUIRED);
        }

        if (resolveUserTeamGender(userId) != teamGender) {
            throw new BusinessException(ErrorCode.TEAM_GENDER_MISMATCH);
        }
    }

    private GTeamGender resolveUserTeamGender(Long userId) {
        UserProfile profile = userProfileRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PROFILE_GENDER_REQUIRED));

        if (profile.getGender() == null) {
            throw new BusinessException(ErrorCode.PROFILE_GENDER_REQUIRED);
        }

        return mapUserGenderToTeamGender(profile.getGender());
    }

    private GTeamGender mapUserGenderToTeamGender(Gender gender) {
        return gender == Gender.MALE ? GTeamGender.M : GTeamGender.F;
    }

    private int requiredTicketsFor(GTeamSize teamSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }
        return teamSize.getValue();
    }

    private List<User> lockAndValidateGroupMatchTickets(GTeamSize teamSize, Collection<Long> userIds) {
        int requiredTickets = requiredTicketsFor(teamSize);
        List<User> users = findUsersForUpdateInOrder(userIds);
        for (User user : users) {
            ensureUserHasEnoughGroupMatchTickets(user, requiredTickets, "과팅 매칭 완료 처리 실패");
        }
        return users;
    }

    private void consumeGroupMatchTicketsAfterFinalRoomCreated(GTeamSize teamSize, List<User> users, Long matchResultId) {
        int requiredTickets = requiredTicketsFor(teamSize);
        for (User user : users) {
            int beforeAmount = user.getTickets();
            user.consumeTickets(requiredTickets);
            ticketLedgerRepository.save(TicketLedger.consumeForGroupMatching(
                    user.getId(), requiredTickets, beforeAmount, user.getTickets(), matchResultId));
            log.info(
                    "과팅 매칭 티켓 차감 완료: userId={}, 차감 티켓={}, 남은 티켓={}",
                    user.getId(),
                    requiredTickets,
                    user.getTickets()
            );
        }
    }

    private void ensureUserHasEnoughGroupMatchTickets(User user, int requiredTickets, String logContext) {
        if (user.getTickets() >= requiredTickets) {
            return;
        }

        log.warn(
                "{}: 티켓이 부족합니다. userId={}, 현재 티켓={}, 필요 티켓={}",
                logContext,
                user.getId(),
                user.getTickets(),
                requiredTickets
        );
        throw new BusinessException(
                ErrorCode.INVALID_REQUEST,
                "과팅에 필요한 티켓이 부족합니다. 현재 티켓: " + user.getTickets() + ", 필요 티켓: " + requiredTickets
        );
    }

    private List<User> findUsersForUpdateInOrder(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }

        LinkedHashSet<Long> uniqueUserIds = userIds.stream()
                .filter(Objects::nonNull)
                .sorted()
                .collect(Collectors.toCollection(LinkedHashSet::new));

        List<User> users = new ArrayList<>(uniqueUserIds.size());
        for (Long userId : uniqueUserIds) {
            User user = userRepository.findByIdForTicketUpdate(userId)
                    .orElseThrow(() -> new AuthException(AuthErrorCode.USER_NOT_FOUND));
            users.add(user);
        }
        return users;
    }

    private String buildFinalRoomName(GTeamSize teamSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }

        String roomName = teamSize.getValue() + ":" + teamSize.getValue() + " 그룹매칭방";
        return truncate(roomName, 100);
    }

    private String buildFinalRoomName(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            throw new BusinessException(ErrorCode.GROUP_MATCH_ARGUMENT_INVALID, "최종 채팅방 이름을 만들 멤버가 없습니다.");
        }

        LinkedHashSet<Long> orderedUserIds = userIds.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<Long, User> userMap = userRepository.findAllById(orderedUserIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));

        String roomName = orderedUserIds.stream()
                .map(userId -> {
                    User user = userMap.get(userId);
                    if (user == null) {
                        throw new AuthException(AuthErrorCode.USER_NOT_FOUND);
                    }
                    String nickname = user.getNickname();
                    if (nickname == null || nickname.isBlank()) {
                        return "사용자" + userId;
                    }
                    return nickname.trim();
                })
                .collect(Collectors.joining(", "));

        return truncate(roomName, 100);
    }

    private String generateUniqueInviteCode() {
        for (int i = 0; i < 20; i++) {
            String candidate = String.format(java.util.Locale.ROOT, "%06d", INVITE_CODE_RANDOM.nextInt(1_000_000));
            if (!temporaryTeamRoomRepository.existsByInviteCode(candidate)) {
                return candidate;
            }
        }
        throw new BusinessException(ErrorCode.INVITE_CODE_GENERATION_FAILED);
    }

    private String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private QueueReconcileResult reconcileQueueUnderLock(GTeamSize teamSize) {
        if (teamSize == null) {
            throw new BusinessException(ErrorCode.TEAM_SIZE_REQUIRED);
        }

        List<GTemporaryTeamRoom> waitingRooms = temporaryTeamRoomRepository.findAllQueueWaitingRooms(teamSize);
        boolean metadataRecovered = recoverMissingQueueMetadata(waitingRooms);

        return new QueueReconcileResult(
                teamSize,
                false,
                metadataRecovered,
                true,
                waitingRooms.size(),
                waitingRooms.size()
        );
    }

    private boolean recoverMissingQueueMetadata(List<GTemporaryTeamRoom> waitingRooms) {
        boolean metadataRecovered = false;

        for (GTemporaryTeamRoom waitingRoom : waitingRooms) {
            String recoveredQueueToken = waitingRoom.getQueueToken();
            if (recoveredQueueToken == null || recoveredQueueToken.isBlank()) {
                recoveredQueueToken = UUID.randomUUID().toString();
            }

            if (waitingRoom.recoverQueueMetadata(recoveredQueueToken)) {
                metadataRecovered = true;
            }
        }

        return metadataRecovered;
    }

    /**
     * 큐 구성 변경 후 같은 인원수 대기열에 남은 모든 팀의 최신 순번을 발행한다.
     * 순번은 상대 팀과 섞지 않고 같은 성별 팀 안에서 queuedAt, id 순으로 계산한다.
     */
    private void publishWaitingQueueSnapshots(GTeamSize teamSize) {
        List<GTemporaryTeamRoom> waitingRooms = temporaryTeamRoomRepository.findAllQueueWaitingRooms(teamSize);
        if (waitingRooms.isEmpty()) {
            return;
        }

        Map<GTeamGender, Integer> totals = new EnumMap<>(GTeamGender.class);
        for (GTemporaryTeamRoom room : waitingRooms) {
            totals.merge(room.getTeamGender(), 1, Integer::sum);
        }

        Map<GTeamGender, Integer> positions = new EnumMap<>(GTeamGender.class);
        for (GTemporaryTeamRoom room : waitingRooms) {
            int position = positions.merge(room.getTeamGender(), 1, Integer::sum);
            matchingEventPublisher.publishQueueSnapshot(new QueueSnapshot(
                    room.getId(),
                    room.getStatus().name(),
                    position,
                    position - 1,
                    totals.get(room.getTeamGender()),
                    null,
                    null
            ));
        }
    }

    /**
     * 큐 락을 잡는 요청의 준비 단계. 트랜잭션 밖에서 실행한다.
     * 팀 인원은 바뀌지 않는 값이라 잠그지 않고 읽고, 그 인원의 락 행이 있는지 확인한다.
     * (트랜잭션 안에서 잠그지 않은 읽기를 먼저 하면 MySQL REPEATABLE READ 스냅샷이 락을 잡기 전 시점에 고정되므로,
     *  큐 락을 잡은 뒤의 첫 읽기가 스냅샷 시점이 되도록 이 읽기를 트랜잭션 밖에 둔다.)
     */
    private GTeamSize prepareQueueLock(Long teamRoomId) {
        GTeamSize teamSize = temporaryTeamRoomRepository.findTeamSizeById(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));
        ensureQueueLockRow(teamSize);
        return teamSize;
    }

    private void ensureQueueLockRow(GTeamSize teamSize) {
        if (knownQueueLockRows.contains(teamSize)) {
            return;
        }
        TransactionTemplate creation = new TransactionTemplate(transactionManager);
        creation.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            creation.executeWithoutResult(status -> {
                if (!queueLockRepository.existsById(teamSize.name())) {
                    queueLockRepository.saveAndFlush(GMatchingQueueLock.of(teamSize));
                }
            });
        } catch (DataAccessException e) {
            // 다른 요청이나 다른 서버가 같은 락 행을 먼저 만들었다. 아래 잠금에서 행이 없으면 그때 실패한다.
            log.info("매칭 큐 락 행을 동시에 만들려 했습니다. teamSize={}", teamSize);
        }
        knownQueueLockRows.add(teamSize);
    }

    /**
     * 대기열을 바꾸는 트랜잭션. 안에서 가장 먼저 큐 락을 잡아야 한다.
     * 락은 커밋이나 롤백 때 풀린다(예전 Redis 락처럼 커밋 전에 풀리지 않는다).
     */
    private <T> T inQueueTransaction(Supplier<T> action) {
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
    }

    /** 요청 경로: 다른 요청이 쥐고 있으면 커밋될 때까지 기다린다. 1초 재시도 후 500으로 실패하던 경로를 대신한다. */
    private void lockQueue(GTeamSize teamSize) {
        queueLockRepository.findForUpdate(teamSize.name())
                .orElseThrow(() -> new BusinessException(ErrorCode.QUEUE_LOCK_FAILED));
    }

    /** 워커 경로: 다른 요청이 쥐고 있으면 기다리지 않는다. 그 요청이 커밋 전에 대기열을 처리한다. */
    private boolean tryLockQueue(GTeamSize teamSize) {
        return queueLockRepository.findForUpdateSkipLocked(teamSize.name()).isPresent();
    }

    private GTemporaryTeamRoom lockTeamRoomOfQueue(Long teamRoomId, GTeamSize lockedTeamSize) {
        GTemporaryTeamRoom teamRoom = temporaryTeamRoomRepository.findByIdForUpdate(teamRoomId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TEAM_ROOM_NOT_FOUND));
        if (teamRoom.getTeamSize() != lockedTeamSize) {
            throw new BusinessException(ErrorCode.TEAM_ROOM_STATE_INVALID);
        }
        return teamRoom;
    }

    private int findQueuePosition(List<Long> queueRoomIds, Long teamRoomId) {
        for (int i = 0; i < queueRoomIds.size(); i++) {
            if (Objects.equals(queueRoomIds.get(i), teamRoomId)) {
                return i;
            }
        }
        return -1;
    }

    public record QueueSnapshot(
            Long teamRoomId,
            String status,
            int position,
            int aheadCount,
            int totalWaitingTeams,
            Long finalGroupRoomId,
            Long finalChatRoomId
    ) {
        public static QueueSnapshot statusOnly(Long teamRoomId, String status) {
            return new QueueSnapshot(teamRoomId, status, 0, 0, 0, null, null);
        }

        public static QueueSnapshot matched(Long teamRoomId, Long finalGroupRoomId, Long finalChatRoomId) {
            return new QueueSnapshot(teamRoomId, GTemporaryTeamRoomStatus.CLOSED.name(), 0, 0, 0, finalGroupRoomId, finalChatRoomId);
        }
    }

    public record MatchSuccessResult(
            Long matchResultId,
            Long finalGroupRoomId,
            Long finalChatRoomId,
            Long firstTeamRoomId,
            Long secondTeamRoomId
    ) {
        public boolean contains(Long teamRoomId) {
            return Objects.equals(firstTeamRoomId, teamRoomId) || Objects.equals(secondTeamRoomId, teamRoomId);
        }
    }

    public record QueueReconcileResult(
            GTeamSize teamSize,
            boolean rebuilt,
            boolean metadataRecovered,
            boolean lockAcquired,
            int waitingTeamCount,
            int redisQueueCount
    ) {
        public static QueueReconcileResult lockBusy(GTeamSize teamSize) {
            return new QueueReconcileResult(teamSize, false, false, false, 0, 0);
        }
    }
}






