package com.cartmate.cartmate.global.inbox;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InboxBacklogMetricsTest {

    private static final ZoneId ZONE = ZoneOffset.ofHours(9);
    private static final Instant T0 = Instant.parse("2026-12-18T00:00:00Z");

    private final InboxEventRepository repository = mock(InboxEventRepository.class);
    private final MutableClock clock = new MutableClock(T0);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private InboxBacklogMetrics metrics;

    @BeforeEach
    void setUp() {
        metrics = new InboxBacklogMetrics(repository, new InboxMetricsProperties(true, Duration.ofSeconds(15)), clock);
        metrics.bindTo(registry);
    }

    @Test
    void 대기_이벤트가_없으면_둘_다_0() {
        when(repository.countByStatus(InboxEventStatus.NEW)).thenReturn(0L);

        refresh();

        assertThat(pending()).isZero();
        assertThat(oldestAgeSeconds()).isZero();
    }

    @Test
    void 대기_시간은_가장_오래된_NEW_이벤트의_수신_시각부터_지금까지() {
        when(repository.countByStatus(InboxEventStatus.NEW)).thenReturn(3L);
        LocalDateTime receivedAt = LocalDateTime.ofInstant(T0, ZONE).minusSeconds(90);
        when(repository.findFirstByStatusOrderByIdAsc(InboxEventStatus.NEW)).thenReturn(Optional.of(() -> receivedAt));

        refresh();
        clock.advance(Duration.ofSeconds(10));   // 다음 조회 전에도 대기 시간은 계속 늘어난다

        assertThat(pending()).isEqualTo(3);
        assertThat(oldestAgeSeconds()).isEqualTo(100);
    }

    @Test
    void 아직_재지_않았거나_값이_주기의_2배보다_오래되면_NaN() {
        assertThat(pending()).isNaN();

        when(repository.countByStatus(InboxEventStatus.NEW)).thenReturn(0L);
        refresh();
        clock.advance(Duration.ofSeconds(31));

        assertThat(pending()).isNaN();
        assertThat(oldestAgeSeconds()).isNaN();
    }

    private void refresh() {
        metrics.refresh();
    }

    private double pending() {
        return registry.get(InboxBacklogMetrics.PENDING_METRIC).gauge().value();
    }

    private double oldestAgeSeconds() {
        return registry.get(InboxBacklogMetrics.OLDEST_AGE_METRIC).timeGauge().value(TimeUnit.SECONDS);
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZONE;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
