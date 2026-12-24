package com.ruoyi.bid.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import java.util.LinkedHashMap;
import java.util.Map;

@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.ruoyi.bid")
public class BidErrors {
    private static final Logger LOG = LoggerFactory.getLogger(BidErrors.class);

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handle(Exception error) {
        BidException problem;
        String trace = BidAudit.trace();
        if (error instanceof BidException business) problem = business;
        else if (error instanceof MaxUploadSizeExceededException)
            problem = new BidException(413, "FILE_TOO_LARGE", "上传文件超过大小限制。");
        else if (error instanceof BindException || error instanceof ServletRequestBindingException
                || error instanceof MethodArgumentTypeMismatchException || error instanceof HttpMessageNotReadableException
                || error instanceof MultipartException)
            problem = BidSupport.invalid("请检查参数类型、必填字段和数据格式。");
        else if (error instanceof TransientDataAccessException)
            problem = new BidException(503, "SERVICE_UNAVAILABLE", "服务繁忙，请沿用原键稍后重试。");
        else {
            // 避免驱动的异常文本带出 SQL 参数或文档正文。
            LOG.error("投标接口异常 trace={} type={} at={}", trace, error.getClass().getName(),
                    error.getStackTrace().length == 0 ? "-" : error.getStackTrace()[0]);
            problem = new BidException(500, "INTERNAL_ERROR", "处理失败，请凭追踪编号核查。");
        }
        var details = new LinkedHashMap<String,Object>(problem.details());
        details.put("traceId", trace);
        details.put("errorCode", problem.code());
        var response = ResponseEntity.status(problem.status()).header("Cache-Control", "no-store");
        if (problem.status() == 503 || problem.status() == 429) response.header("Retry-After", "3");
        return response.body(Map.of("code", problem.status(), "msg", problem.getMessage(), "data", details));
    }
}
