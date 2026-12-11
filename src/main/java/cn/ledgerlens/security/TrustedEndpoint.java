package cn.ledgerlens.security;

import java.net.URI;

/**
 * 校验配置中的外部服务地址，要求使用可信连接所需的 HTTPS 形式。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class TrustedEndpoint {
    private TrustedEndpoint() {
    }

    public static void requireHttps(URI uri) {
        if (!"https".equals(
            uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Expected trusted HTTPS URL");
        }
    }
}
