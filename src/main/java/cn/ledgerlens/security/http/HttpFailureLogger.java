package cn.ledgerlens.security.http;

import org.springframework.http.converter.HttpMessageNotReadableException;
import cn.ledgerlens.observability.FailureLog;
import cn.ledgerlens.shared.Problem;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/**
 * 记录本产品 MVC 接口的服务端故障，随后由原有解析器生成 HTTP 响应。
 *
 * @author LedgerLens
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class HttpFailureLogger implements HandlerExceptionResolver {
    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
        Object handler, Exception failure) {
        if (handler instanceof HandlerMethod method
            && method.getBeanType().getPackageName().startsWith("cn.ledgerlens.")
            && isServerFailure(failure)) {
            FailureLog.warn(HttpFailureLogger.class, failure, "HTTP handler {}.{} failed",
                method.getBeanType().getSimpleName(), method.getMethod().getName());
        }
        return null;
    }

    private static boolean isServerFailure(Exception failure) {
        if (failure instanceof Problem problem) {
            return problem.status().is5xxServerError();
        }
        if (failure instanceof HttpMessageNotReadableException) {
            return false;
        }
        return !(failure instanceof ErrorResponse error) || error.getStatusCode().is5xxServerError();
    }
}
