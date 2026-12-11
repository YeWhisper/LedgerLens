package cn.ledgerlens.shared;

import org.springframework.http.HttpStatus;

/**
 * 将业务错误码与 HTTP 状态绑定，供各接口返回一致的错误结果。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
public final class Problem extends RuntimeException {
    private final HttpStatus status;

    public Problem(HttpStatus status, String code) {
        this(status, code, null);
    }

    public Problem(HttpStatus status, String code, Throwable cause) {
        super(code, cause);
        this.status = status;
    }

    public static Problem bad(String code) {
        return new Problem(HttpStatus.BAD_REQUEST, code);
    }

    public static Problem bad(String code, Throwable cause) {
        return new Problem(HttpStatus.BAD_REQUEST, code, cause);
    }

    public static Problem missing() {
        return new Problem(HttpStatus.NOT_FOUND, "NOT_FOUND");
    }

    public static Problem conflict(String code) {
        return new Problem(HttpStatus.CONFLICT, code);
    }

    public HttpStatus status() {
        return status;
    }
}
