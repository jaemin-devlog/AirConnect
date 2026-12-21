package univ.airconnect.chat.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class ChatDeliveryExecutorTest {

    private ChatDeliveryExecutor executor;

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.stop();
        }
    }

    @Test
    void sameRoomRunsInSubmissionOrderOnOneThread() throws Exception {
        executor = new ChatDeliveryExecutor(4, 1000);
        executor.start();
        List<Integer> order = new CopyOnWriteArrayList<>();
        List<String> threads = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(200);

        for (int i = 0; i < 200; i++) {
            int value = i;
            executor.execute(7L, "test", () -> {
                order.add(value);
                threads.add(Thread.currentThread().getName());
                done.countDown();
            });
        }

        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(order).isSorted().hasSize(200);
        assertThat(threads).containsOnly(threads.get(0));
        assertThat(threads.get(0)).startsWith("chat-delivery-async-");
    }

    @Test
    void failingTaskDoesNotStopLaterTasksOfTheSameRoom() throws Exception {
        executor = new ChatDeliveryExecutor(1, 10);
        executor.start();
        CountDownLatch later = new CountDownLatch(1);

        executor.execute(1L, "test", () -> { throw new IllegalStateException("redis down"); });
        executor.execute(1L, "test", later::countDown);

        assertThat(later.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void fullQueueDropsTaskWithoutFailingTheCaller() throws Exception {
        executor = new ChatDeliveryExecutor(1, 1);
        executor.start();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger ran = new AtomicInteger();

        executor.execute(1L, "test", () -> {
            started.countDown();
            awaitQuietly(release);
            ran.incrementAndGet();
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        executor.execute(1L, "test", ran::incrementAndGet); // queued
        assertThatCode(() -> executor.execute(1L, "test", ran::incrementAndGet)).doesNotThrowAnyException(); // rejected

        release.countDown();
        executor.stop();
        assertThat(ran.get()).isEqualTo(2);
    }

    @Test
    void stopDrainsQueuedTasks() {
        executor = new ChatDeliveryExecutor(2, 100);
        executor.start();
        AtomicInteger ran = new AtomicInteger();
        for (long room = 0; room < 50; room++) {
            executor.execute(room, "test", ran::incrementAndGet);
        }

        executor.stop();

        assertThat(ran.get()).isEqualTo(50);
        assertThat(executor.isRunning()).isFalse();
    }

    @Test
    void springBeanRunsOffTheCallerThread() throws Exception {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext(ChatDeliveryExecutor.class)) {
            ChatDeliveryExecutor bean = context.getBean(ChatDeliveryExecutor.class);
            List<String> seen = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);

            bean.execute(1L, "test", () -> {
                seen.add(Thread.currentThread().getName());
                done.countDown();
            });

            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(seen).singleElement().asString().startsWith("chat-delivery-async-");
        }
    }

    @Test
    void inlineRunsOnCallerThread() {
        executor = ChatDeliveryExecutor.inline();
        String caller = Thread.currentThread().getName();
        List<String> seen = new CopyOnWriteArrayList<>();

        executor.execute(1L, "test", () -> seen.add(Thread.currentThread().getName()));

        assertThat(seen).containsExactly(caller);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
