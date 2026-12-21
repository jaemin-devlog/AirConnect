package univ.airconnect.chat.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

/**
 * 채팅방 Redis 채널(채널 이름 = 채팅방 id)을 서버 기동 시 패턴 하나로 구독한다.
 *
 * <p>예전에는 사용자가 방을 구독할 때마다 그 방 채널을 리스너 컨테이너에 추가하고, 마지막 세션이 나가면 뺐다.
 * 서버가 막 떠서 Redis 구독 연결을 만드는 동안 여러 방 채널이 동시에 추가되면 일부가 빠졌고,
 * 빠진 방은 메시지가 DB에는 저장돼도 이 서버에 붙은 사용자에게 실시간으로 전달되지 않았다
 * (부하 측정: 재시작 직후 50개 방 동시 구독 시 36개만 구독됨).
 * 컨테이너가 시작되기 전에 패턴 하나만 등록하면 동적으로 추가·삭제할 일이 없어 그 경합이 사라진다.
 *
 * <p>채널 이름은 기존과 같은 방 id 문자열이라, Blue-Green 전환 중 이전 버전 서버가 발행한 메시지도 그대로 받는다.
 * 대신 모든 방 메시지가 모든 서버로 오고, 구독자가 없는 방 메시지는 STOMP 브로커가 버린다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatRoomChannelSubscription {

    /** 방 id는 1 이상의 정수라 첫 글자가 1~9인 채널만 받는다. 다른 Redis 채널("push:dispatch:matching" 등)과 겹치지 않는다. */
    static final PatternTopic ROOM_CHANNELS = new PatternTopic("[1-9]*");

    private final RedisMessageListenerContainer container;
    private final RedisSubscriber subscriber;

    @PostConstruct
    void subscribe() {
        container.addMessageListener(subscriber, ROOM_CHANNELS);
        log.info("Chat room channels subscribed by pattern {}", ROOM_CHANNELS.getTopic());
    }
}
