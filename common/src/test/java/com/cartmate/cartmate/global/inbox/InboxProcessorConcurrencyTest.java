package com.cartmate.cartmate.global.inbox;

import com.cartmate.cartmate.global.kafka.EventEnvelopeReader;
import com.cartmate.cartmate.global.observability.TraceparentSupport;
import com.cartmate.cartmate.global.outbox.NonRetryableRelayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Limit;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InboxProcessorConcurrencyTest {

    private final InboxEventRepository repository = mock(InboxEventRepository.class);
    private final InboxWorker worker = mock(InboxWorker.class);
    private final EventEnvelopeReader envelopeReader = new EventEnvelopeReader(new ObjectMapper());
    private final Map<Long, String> keyOf = new HashMap<>();
    private InboxProcessor processor;

    @AfterEach
    void tearDown() {
        if (processor != null) {
            processor.close();
        }
    }

    @Test
    void 같은_주문은_순서대로_한_번에_하나씩_다른_주문끼리는_동시에_처리하고_모두_끝난_뒤_돌아온다() {
        // 주문 1: 행 1 · 3 · 5, 주문 2: 행 2, 주문 3: 행 4
        givenBatch(row(1, "1"), row(2, "2"), row(3, "1"), row(4, "3"), row(5, "1"));
        CountDownLatch firstOfEachOrder = new CountDownLatch(3);
        AtomicBoolean overlapped = new AtomicBoolean(true);
        Map<String, AtomicInteger> inFlight = new ConcurrentHashMap<>();
        AtomicBoolean sameOrderOverlapped = new AtomicBoolean(false);
        List<Long> done = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            String key = keyOf.get(id);
            if (inFlight.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet() > 1) {
                sameOrderOverlapped.set(true);
            }
            if (Set.of(1L, 2L, 4L).contains(id)) {
                firstOfEachOrder.countDown();
                // 차례로 처리하면 나머지 두 주문이 시작되지 않아 여기서 시간 초과된다
                if (!firstOfEachOrder.await(5, TimeUnit.SECONDS)) {
                    overlapped.set(false);
                }
            }
            Thread.sleep(10);
            inFlight.get(key).decrementAndGet();
            done.add(id);
            return null;
        }).when(worker).process(anyLong());
        processor = processor(4);

        processor.process();

        assertThat(done).hasSize(5);
        assertThat(overlapped).isTrue();
        assertThat(sameOrderOverlapped).isFalse();
        assertThat(done.stream().filter(id -> keyOf.get(id).equals("1")).toList()).containsExactly(1L, 3L, 5L);
    }

    @Test
    void 봉투를_읽을_수_없는_행은_혼자_실패로_기록되고_나머지는_처리된다() {
        InboxEvent broken = row(2, null);
        ReflectionTestUtils.setField(broken, "envelope", "깨진 봉투");
        givenBatch(row(1, "1"), broken, row(3, "2"));
        List<Long> done = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            if (id == 2L) {
                throw new NonRetryableRelayException("이벤트를 되돌릴 수 없다", null);
            }
            done.add(id);
            return null;
        }).when(worker).process(anyLong());
        processor = processor(4);

        processor.process();

        assertThat(done).containsExactlyInAnyOrder(1L, 3L);
        verify(worker).markFailed(eq(2L), any());
    }

    @Test
    void 동시_처리_수가_1이면_스케줄러_스레드에서_한_건씩_차례로_처리한다() {
        givenBatch(row(1, "1"), row(2, "2"), row(3, "3"));
        List<String> threads = Collections.synchronizedList(new ArrayList<>());
        List<Long> done = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            threads.add(Thread.currentThread().getName());
            done.add(invocation.getArgument(0));
            return null;
        }).when(worker).process(anyLong());
        processor = processor(1);

        processor.process();

        assertThat(done).containsExactly(1L, 2L, 3L);
        assertThat(threads).containsOnly(Thread.currentThread().getName());
    }

    private InboxProcessor processor(int concurrency) {
        InboxProcessorProperties properties = new InboxProcessorProperties(Duration.ofSeconds(1), Duration.ofSeconds(1),
                100, 15, Duration.ofSeconds(1), Duration.ofMinutes(10), concurrency);
        return new InboxProcessor(repository, worker, properties, TraceparentSupport.noop(), envelopeReader);
    }

    private void givenBatch(InboxEvent... rows) {
        when(repository.findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                eq(InboxEventStatus.NEW), any(LocalDateTime.class), any(Limit.class)))
                .thenReturn(List.of(rows));
    }

    private InboxEvent row(long id, String orderId) {
        keyOf.put(id, orderId == null ? "row-" + id : orderId);
        InboxEvent row = new InboxEvent();
        ReflectionTestUtils.setField(row, "id", id);
        ReflectionTestUtils.setField(row, "eventId", "event-" + id);
        ReflectionTestUtils.setField(row, "eventType", "OrderCanceledEvent");
        ReflectionTestUtils.setField(row, "topic", "cartmate.order.order-canceled");
        ReflectionTestUtils.setField(row, "status", InboxEventStatus.NEW);
        ReflectionTestUtils.setField(row, "envelope", """
                {"eventId":"event-%d","eventType":"OrderCanceledEvent","topic":"cartmate.order.order-canceled",\
                "aggregateType":"Order","aggregateId":"%s","occurredAt":"2026-12-10T10:00:00","version":1,"payload":"{}"}"""
                .formatted(id, orderId));
        return row;
    }
}
