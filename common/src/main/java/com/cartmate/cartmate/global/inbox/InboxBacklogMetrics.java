package com.cartmate.cartmate.global.inbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

// 인박스 대기 지표. Kafka lag은 받자마자 인박스에 저장하고 오프셋을 커밋해서 금방 0이 되므로, 실제 대기는 여기서 본다.
// - inbox.pending.events: 처리 대기(NEW) 건수. 재시도 대기 중인 건도 넣는다
// - inbox.oldest.pending.age: 가장 오래 기다린 NEW 이벤트의 대기 시간(초). 재시도에 갇힌 이벤트도 여기서 계속 늘어난다
// DB는 주기마다 서버 한 대만 잰다(ShedLock). gauge는 잰 값을 읽기만 하고, 값이 오래되면 NaN을 내서 락을 못 잡은 서버의 옛 값이 섞이지 않게 한다.
// 그래서 Grafana에서는 서비스별 max로 본다. 대기 이벤트가 없으면 0이다
@Slf4j
public class InboxBacklogMetrics implements MeterBinder {

    public static final String LOCK_NAME = "inboxMetrics";
    static final String PENDING_METRIC = "inbox.pending.events";
    static final String OLDEST_AGE_METRIC = "inbox.oldest.pending.age";

    private final InboxEventRepository inboxEventRepository;
    private final Duration staleAfter;
    private final Clock clock;

    private volatile Snapshot snapshot;

    public InboxBacklogMetrics(InboxEventRepository inboxEventRepository, InboxMetricsProperties properties) {
        this(inboxEventRepository, properties, Clock.systemDefaultZone());
    }

    InboxBacklogMetrics(InboxEventRepository inboxEventRepository, InboxMetricsProperties properties, Clock clock) {
        this.inboxEventRepository = inboxEventRepository;
        this.staleAfter = properties.staleAfter();
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder(PENDING_METRIC, this, InboxBacklogMetrics::pendingEvents)
                .description("처리 대기 중인 인박스 이벤트 수(NEW)")
                .register(registry);
        TimeGauge.builder(OLDEST_AGE_METRIC, this, TimeUnit.SECONDS, InboxBacklogMetrics::oldestPendingAgeSeconds)
                .description("가장 오래 기다린 인박스 이벤트의 대기 시간")
                .register(registry);
    }

    // lockAtLeastFor: 다른 서버가 같은 주기 안에 또 재지 않게 잡아 둔다(주기 15초보다 짧게)
    @Scheduled(
            fixedDelayString = "${custom.inbox.metrics.interval:PT15S}",
            initialDelayString = "${custom.inbox.metrics.interval:PT15S}"
    )
    @SchedulerLock(name = LOCK_NAME, lockAtMostFor = "PT1M", lockAtLeastFor = "PT10S")
    public void refresh() {
        try {
            long pending = inboxEventRepository.countByStatus(InboxEventStatus.NEW);
            LocalDateTime oldestReceivedAt = pending == 0 ? null
                    : inboxEventRepository.findFirstByStatusOrderByIdAsc(InboxEventStatus.NEW)
                            .map(InboxEventRepository.ReceivedAt::getReceivedAt)
                            .orElse(null);
            snapshot = new Snapshot(pending, oldestReceivedAt, clock.instant());
        } catch (RuntimeException e) {
            // 지표 때문에 다른 일이 멈추지 않게 한다. 값은 갱신되지 않아 곧 NaN이 된다
            log.warn("인박스 대기 지표 조회 실패", e);
        }
    }

    double pendingEvents() {
        Snapshot current = freshSnapshot();
        return current == null ? Double.NaN : current.pending();
    }

    double oldestPendingAgeSeconds() {
        Snapshot current = freshSnapshot();
        if (current == null) {
            return Double.NaN;
        }
        if (current.oldestReceivedAt() == null) {
            return 0;
        }
        // receivedAt은 InboxWriter가 LocalDateTime.now()(서버 기본 시간대)로 남긴다
        Duration age = Duration.between(current.oldestReceivedAt(), LocalDateTime.now(clock));
        return age.isNegative() ? 0 : age.toMillis() / 1000.0;
    }

    private Snapshot freshSnapshot() {
        Snapshot current = snapshot;
        if (current == null || current.measuredAt().plus(staleAfter).isBefore(clock.instant())) {
            return null;
        }
        return current;
    }

    private record Snapshot(long pending, LocalDateTime oldestReceivedAt, Instant measuredAt) {
    }
}
