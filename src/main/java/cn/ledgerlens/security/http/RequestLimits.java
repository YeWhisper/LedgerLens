package cn.ledgerlens.security.http;

import cn.ledgerlens.LedgerLens;
import cn.ledgerlens.shared.Problem;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.util.Map;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * 在 JSON 请求反序列化前限制请求体大小，并将已知业务异常转换为 HTTP 响应。
 *
 * @author LedgerLens
 * @since 2.0.0
 */
@RestControllerAdvice(basePackageClasses = LedgerLens.class)
class RequestLimits extends RequestBodyAdviceAdapter {
    private static final int MAX_BYTES = 64 * 1024;

    @Override
    public boolean supports(MethodParameter p, Type t, Class<? extends HttpMessageConverter<?>> c) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage msg, MethodParameter p, Type t,
        Class<? extends HttpMessageConverter<?>> c) throws IOException {
        if (msg.getHeaders().getContentLength() > MAX_BYTES) {
            throw tooLarge();
        }
        // 流式传输可以省略 Content-Length，因此反序列化前还需限制实际字节数。
        byte[] bytes = msg.getBody().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw tooLarge();
        }
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(bytes);
            }

            @Override
            public HttpHeaders getHeaders() {
                return msg.getHeaders();
            }
        };
    }

    private Problem tooLarge() {
        return new Problem(HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE");
    }

    @ExceptionHandler(Problem.class)
    ResponseEntity<?> problem(Problem p) {
        return ResponseEntity.status(p.status()).body(Map.of("code", p.getMessage()));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<?> invalid(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_BODY"));
    }
}
