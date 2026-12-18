package com.cartmate.cartmate.global.inbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

// 인박스 대기 지표(InboxBacklogMetrics). 문제가 생기면 enabled=false로 끈다
@ConfigurationProperties(prefix = "custom.inbox.metrics")
public record InboxMetricsProperties(
        @DefaultValue("true") boolean enabled,
        // DB를 재는 주기. 서버 여러 대 중 한 대만 잰다(ShedLock). 너무 짧게 잡지 않는다
        @DefaultValue("PT15S") Duration interval
) {

    // 이보다 오래된 값은 내보내지 않는다(NaN): 락을 못 잡은 서버가 옛 값을 계속 내보내지 않게
    public Duration staleAfter() {
        return interval.multipliedBy(2);
    }
}
