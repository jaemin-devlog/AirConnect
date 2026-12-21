package univ.airconnect.chat.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 커밋된 채팅 전달 이벤트를 요청 스레드 밖에서 보낸다.
 *
 * <p>예전에는 커밋 직후(afterCommit) 요청 스레드가 직접 전달했다. 그 시점에도 요청의 DB 연결은 아직 반납되지 않았는데,
 * 전달은 REQUIRES_NEW라 연결을 하나 더 빌려야 했다. 동시에 들어온 요청이 커넥션 풀 크기(기본 10)를 넘으면
 * 모든 요청이 "연결 하나 쥐고 하나 더 기다리는" 상태가 되어 풀이 교착됐다(부하 측정: 초당 20건에서 재현).
 * 여기서는 요청 스레드가 작업을 큐에 넣고 바로 돌아가므로, 전달 스레드는 연결을 하나만 쓴다.
 *
 * <p>같은 방의 이벤트는 항상 같은 스레드가 넣은 순서대로 처리해 방 안의 메시지 순서를 지킨다.
 * 큐가 가득 차거나 전달이 실패해도 이벤트는 DB(chat_delivery_events)에 남아 있으므로 {@link ChatDeliveryWorker}가 다시 보낸다.
 */
@Slf4j
@Component
public class ChatDeliveryExecutor implements SmartLifecycle {

    private final ThreadPoolExecutor[] stripes;
    private volatile boolean running;

    // 생성자가 둘이라 명시하지 않으면 Spring이 아래의 인자 없는(즉시 실행) 생성자를 고른다.
    @Autowired
    public ChatDeliveryExecutor(@Value("${chat.delivery.async-threads:4}") int threads,
                                @Value("${chat.delivery.async-queue-capacity:2000}") int queueCapacity) {
        if (threads < 1 || queueCapacity < 1) {
            throw new IllegalArgumentException("chat.delivery async threads and queue capacity must be positive");
        }
        this.stripes = new ThreadPoolExecutor[threads];
        for (int i = 0; i < threads; i++) {
            String name = "chat-delivery-async-" + i;
            stripes[i] = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(queueCapacity), runnable -> {
                        Thread thread = new Thread(runnable, name);
                        thread.setDaemon(true);
                        return thread;
                    }, new ThreadPoolExecutor.AbortPolicy());
        }
    }

    /** 테스트용: 호출한 스레드에서 바로 실행한다. */
    private ChatDeliveryExecutor() {
        this.stripes = new ThreadPoolExecutor[0];
    }

    public static ChatDeliveryExecutor inline() {
        return new ChatDeliveryExecutor();
    }

    public void execute(Long roomId, String operation, Runnable task) {
        Runnable safeTask = () -> {
            try {
                task.run();
            } catch (RuntimeException failure) {
                // 이벤트는 DB에 남아 있으므로 재시도 워커가 이어서 처리한다.
                log.warn("Async chat delivery failed; retry worker will resend. operation={}", operation, failure);
            }
        };
        if (stripes.length == 0) {
            safeTask.run();
            return;
        }
        ThreadPoolExecutor stripe = stripes[Math.floorMod(Objects.hashCode(roomId), stripes.length)];
        try {
            stripe.execute(safeTask);
        } catch (RejectedExecutionException rejected) {
            log.warn("Async chat delivery queue full or stopped; retry worker will send. operation={}, roomId={}",
                    operation, roomId);
        }
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * 웹 서버가 처리 중인 요청을 다 끝낸 뒤 멈춘다(웹 서버 graceful shutdown보다 낮은 phase).
     * 남은 큐는 최대 10초 동안 비우고, 그래도 남은 이벤트는 DB에 남아 다음 서버의 재시도 워커가 보낸다.
     */
    @Override
    public void stop() {
        running = false;
        for (ThreadPoolExecutor stripe : stripes) {
            stripe.shutdown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (ThreadPoolExecutor stripe : stripes) {
            try {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0 || !stripe.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    log.warn("Async chat delivery queue not drained before shutdown; left {} events to retry worker",
                            stripe.shutdownNow().size());
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                stripe.shutdownNow();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return SmartLifecycle.DEFAULT_PHASE - 4096;
    }
}
