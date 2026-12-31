package com.dorisjobs.job;

import static com.dorisjobs.sql.SqlPolicy.require;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("platform.job-retry")
public record JobRetryConfig(@DefaultValue("true") boolean enabled,
                             @DefaultValue("3") int maxAttempts,
                             @DefaultValue("60") int delaySeconds,
                             @DefaultValue("1800") int pollIntervalSeconds) {
    /** 校验自动重跑策略的次数和时间范围，非法配置阻止启动。 */
    public JobRetryConfig {
        require(maxAttempts>=0&&maxAttempts<=10,"定时 Job 自动重跑次数须为 0 到 10");
        require(delaySeconds>=1&&delaySeconds<=3600,"定时 Job 重跑间隔须为 1 到 3600 秒");
        require(pollIntervalSeconds>=1&&pollIntervalSeconds<=3600,"定时 Job 检查间隔须为 1 到 3600 秒");
    }
}
