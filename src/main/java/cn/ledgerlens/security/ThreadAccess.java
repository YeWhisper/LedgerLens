package cn.ledgerlens.security;

import cn.ledgerlens.shared.Problem;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 会话及其中的文件只能由本租户的创建者读取。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@Component
public class ThreadAccess {
    private final ThreadMapper mapper;

    public ThreadAccess(ThreadMapper mapper) {
        this.mapper = mapper;
    }

    public void requireOwner(Identity who, UUID thread) {
        if (!mapper.owned(thread, who.tenant(), who.user())) {
            throw Problem.missing();
        }
    }
}
