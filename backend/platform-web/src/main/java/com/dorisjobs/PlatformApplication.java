package com.dorisjobs;

import com.dorisjobs.job.JobRetryConfig;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableConfigurationProperties({PlatformConfig.class,JobRetryConfig.class})
@EnableScheduling
public class PlatformApplication {
    /** 启动 Spring Boot，加载配置、Web 接口和后台定时任务。 */
    public static void main(String[] args) { SpringApplication.run(PlatformApplication.class, args); }
}
