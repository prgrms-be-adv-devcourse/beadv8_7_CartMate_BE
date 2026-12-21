package com.cartmate.cartmate.global.inbox;

import com.cartmate.cartmate.global.event.EventEnvelope;
import com.cartmate.cartmate.global.kafka.EventEnvelopeReader;
import com.cartmate.cartmate.global.observability.TraceparentSupport;
import com.cartmate.cartmate.global.outbox.NonRetryableRelayException;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.data.domain.Limit;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// concurrency(기본 1)가 1이면 예전처럼 스케줄러 스레드에서 한 건씩 차례로 처리한다
@Slf4j
public class InboxProcessor implements AutoCloseable {

    public static final String LOCK_NAME = "inboxProcessor";
    static final String SPAN_NAME = "inbox.process";

    private final InboxEventRepository inboxEventRepository;
    private final InboxWorker worker;
    private final InboxProcessorProperties properties;
    private final TraceparentSupport traceparentSupport;

    private final EventEnvelopeReader envelopeReader;
    private final ExecutorService executor;

    public InboxProcessor(InboxEventRepository inboxEventRepository, InboxWorker worker,
                          InboxProcessorProperties properties, TraceparentSupport traceparentSupport,
                          EventEnvelopeReader envelopeReader) {
        this.inboxEventRepository = inboxEventRepository;
        this.worker = worker;
        this.properties = properties;
        this.traceparentSupport = traceparentSupport;
        this.envelopeReader = envelopeReader;
        this.executor = properties.concurrency() > 1 ? newExecutor(properties.concurrency()) : null;
    }

    @Scheduled(
            fixedDelayString = "${custom.inbox.processor.fixed-delay:PT1S}",
            initialDelayString = "${custom.inbox.processor.initial-delay:PT1S}"
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT5M")
    public void process() {
        List<InboxEvent> batch = inboxEventRepository.findByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                InboxEventStatus.NEW, LocalDateTime.now(), Limit.of(properties.batchSize()));
        if (executor == null) {
            batch.forEach(this::processInSpan);
            return;
        }
        // 같은 aggregate(Kafka 키와 같은 값) 이벤트는 한 묶음으로 id 순서대로, 다른 aggregate끼리만 동시에 처리한다.
        // 묶음을 모두 끝낸 뒤 돌아가므로 다음 배치는 이번 배치가 끝난 뒤에 읽고(ShedLock도 그동안 잡혀 있다), 배치 사이 순서도 지켜진다
        List<Future<?>> running = new ArrayList<>();
        for (List<InboxEvent> group : groupByAggregate(batch)) {
            running.add(executor.submit(() -> group.forEach(this::processInSpan)));
        }
        awaitAll(running);
    }

    @Override
    public void close() {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    // 행마다 수신 시점의 trace를 부모로 span을 연다. 처리할 행이 없으면 span도 trace도 생기지 않는다
    private void processInSpan(InboxEvent row) {
        traceparentSupport.runInSpan(SPAN_NAME, row.getTraceparent(),
                Map.of("event.type", row.getEventType()), () -> processOne(row));
    }

    private Collection<List<InboxEvent>> groupByAggregate(List<InboxEvent> batch) {
        Map<String, List<InboxEvent>> groups = new LinkedHashMap<>();
        for (InboxEvent row : batch) {
            groups.computeIfAbsent(aggregateKey(row), key -> new ArrayList<>()).add(row);
        }
        return groups.values();
    }

    // 토픽은 키에 넣지 않는다: 같은 주문의 다른 토픽 이벤트(생성 · 취소 등)도 지금처럼 차례로 처리되게.
    // 봉투를 읽을 수 없는 행은 혼자 한 묶음으로 두고, 처리 단계(InboxWorker)가 지금처럼 실패로 기록한다
    private String aggregateKey(InboxEvent row) {
        try {
            EventEnvelope envelope = envelopeReader.envelope(row.getEnvelope());
            if (envelope.aggregateId() != null && !envelope.aggregateId().isBlank()) {
                return envelope.aggregateType() + ":" + envelope.aggregateId();
            }
        } catch (RuntimeException e) {
            // 아래로
        }
        return "inbox-row:" + row.getId();
    }

    private static void awaitAll(List<Future<?>> running) {
        for (Future<?> future : running) {
            try {
                future.get();
            } catch (ExecutionException e) {
                log.warn("인박스 묶음 처리 중 예외", e.getCause());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static ExecutorService newExecutor(int threads) {
        AtomicInteger sequence = new AtomicInteger();
        return Executors.newFixedThreadPool(threads, task -> {
            Thread thread = new Thread(task, "inbox-worker-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    private void processOne(InboxEvent row) {
        try {
            worker.process(row.getId());
        } catch (NonRetryableRelayException e) {
            giveUp(row, e);
        } catch (Exception e) {
            recordFailure(row, e);
        }
    }

    private void recordFailure(InboxEvent row, Exception cause) {
        try {
            int attempts = row.getAttempts() + 1;
            if (worker.recordFailure(row.getId(), describe(cause))) {
                log.atError().addKeyValue("event", "inbox.failed")
                        .addKeyValue("eventId", row.getEventId()).addKeyValue("eventType", row.getEventType())
                        .addKeyValue("attempts", attempts).addKeyValue("error", describe(cause))
                        .setCause(cause)
                        .log("인박스 처리 포기: eventId={} type={} attempts={}",
                                row.getEventId(), row.getEventType(), attempts);
            } else {
                log.warn("인박스 처리 실패, 다시 시도: eventId={} type={} attempts={}",
                        row.getEventId(), row.getEventType(), attempts, cause);
            }
        } catch (Exception e) {
            log.warn("인박스 실패 기록 실패: eventId={} type={}", row.getEventId(), row.getEventType(), e);
        }
    }

    private void giveUp(InboxEvent row, NonRetryableRelayException cause) {
        try {
            worker.markFailed(row.getId(), describe(cause));
            log.atError().addKeyValue("event", "inbox.failed")
                    .addKeyValue("eventId", row.getEventId()).addKeyValue("eventType", row.getEventType())
                    .addKeyValue("attempts", row.getAttempts() + 1).addKeyValue("error", describe(cause))
                    .setCause(cause)
                    .log("인박스 처리 포기(다시 시도해도 실패): eventId={} type={}", row.getEventId(), row.getEventType());
        } catch (Exception e) {
            log.warn("인박스 실패 기록 실패: eventId={} type={}", row.getEventId(), row.getEventType(), e);
        }
    }

    private static String describe(Exception e) {
        String message = e.getMessage();
        return message == null ? e.getClass().getName() : e.getClass().getSimpleName() + ": " + message;
    }
}
