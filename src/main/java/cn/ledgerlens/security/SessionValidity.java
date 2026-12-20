package cn.ledgerlens.security;

import org.springframework.security.oauth2.jwt.Jwt;

/** 对已验签的令牌复核会话，供请求入口和长连接共用。 */
@FunctionalInterface
public interface SessionValidity {
    /** 当前认证模式下，令牌对应的会话是否仍有效。 */
    boolean active(Jwt jwt);
}
