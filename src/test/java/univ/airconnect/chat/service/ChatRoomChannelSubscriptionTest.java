package univ.airconnect.chat.service;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.Topic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class ChatRoomChannelSubscriptionTest {

    @Test
    void subscribesAllRoomChannelsWithOnePatternAtStartup() {
        RedisMessageListenerContainer container = mock(RedisMessageListenerContainer.class);
        RedisSubscriber subscriber = mock(RedisSubscriber.class);
        ArgumentCaptor<Topic> topic = ArgumentCaptor.forClass(Topic.class);

        new ChatRoomChannelSubscription(container, subscriber).subscribe();

        verify(container).addMessageListener(org.mockito.ArgumentMatchers.eq(subscriber), topic.capture());
        verifyNoMoreInteractions(container);
        assertThat(topic.getValue().getTopic()).isEqualTo("[1-9]*");
    }
}
