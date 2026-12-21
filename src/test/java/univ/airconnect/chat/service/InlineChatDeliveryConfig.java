package univ.airconnect.chat.service;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Runs the after-commit delivery fast path on the caller thread so tests can assert right after a send. */
@TestConfiguration(proxyBeanMethods = false)
public class InlineChatDeliveryConfig {
    @Bean
    ChatDeliveryExecutor chatDeliveryExecutor() {
        return ChatDeliveryExecutor.inline();
    }
}
