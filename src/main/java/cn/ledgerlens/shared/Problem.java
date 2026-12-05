package cn.ledgerlens.shared;

import org.springframework.http.HttpStatus;

public final class Problem extends RuntimeException {
    private final HttpStatus status;

    public Problem(HttpStatus status, String code) {
        super(code);
        this.status = status;
    }

    public static Problem bad(String code) {
        return new Problem(HttpStatus.BAD_REQUEST, code);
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
