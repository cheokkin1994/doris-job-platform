package com.dorisjobs;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("platform")
public record PlatformConfig(String mode, int queryTimeoutSeconds, int queryMaxRows, int maxBackfillDays,
                             Doris doris, Auth auth) {
    /** 判断当前是否使用本地 demo 模式。 */
    public boolean demo() { return "demo".equals(mode); }
    public record Doris(String url, String database, String username, String password, String readUsername,
                        String readPassword, String testDatabaseSuffix) {}
    public record Auth(String username, String password) {}
}
