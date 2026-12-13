package com.insight.gateway.filter;

import com.insight.gateway.common.dto.LogDto;
import com.insight.utils.Json;
import com.insight.utils.Util;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * @author 宣炳刚
 * @date 2017/10/06
 * @remark 调试信息过滤器
 */
@Component
public class LogFilter implements WebFilter, Ordered {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private static final int MAX_LOG_BODY_BYTES = 1024 * 1024;
    private final List<String> allowHeaders = List.of("Accept", "Accept-Encoding", "Authorization", "Content-Type", "Host", "fingerprint", "User-Agent");
    private static final List<String> TRUSTED_HEADERS = List.of("loginInfo", "requestId", "fingerprint", "token", "key");

    /**
     * 请求信息日志过滤器
     *
     * @param exchange ServerWebExchange
     * @param chain    GatewayFilterChain
     * @return Mono
     */
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        var headers = request.getHeaders();
        var source = getIp(request);
        var remote = request.getRemoteAddress();
        if (Util.isEmpty(source) && remote != null && remote.getAddress() != null) {
            source = remote.getAddress().getHostAddress();
        }

        var token = headers.getFirst("Authorization");
        var userAgent = headers.getFirst("User-Agent");
        var path = request.getPath();
        var requestId = Util.uuid();
        var fingerprint = Util.md5(source + userAgent + token);

        request = exchange.getRequest().mutate()
                .headers(h -> TRUSTED_HEADERS.forEach(h::remove))
                .header("requestId", requestId)
                .header("fingerprint", fingerprint)
                .build();
        exchange = exchange.mutate().request(request).build();
        exchange.getAttributes().put("requestId", requestId);

        // 处理请求头
        var headerMap = request.getHeaders().toSingleValueMap().entrySet().stream()
                .filter(e -> allowHeaders.stream().anyMatch(i -> i.equalsIgnoreCase(e.getKey())))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        // 构造入参对象
        var method = request.getMethod();
        var log = new LogDto();
        log.setRequestId(requestId);

        var tokenKey = Util.isNotEmpty(token) ? Json.toToken(token) : null;
        if (tokenKey != null) {
            log.setAppId(tokenKey.getAppId());
        }

        log.setSource(source);
        log.setMethod(method.name());
        log.setUrl(path.value());
        log.setHeaders(headerMap);

        // 读取请求参数
        var params = request.getQueryParams();
        log.setParams(params.isEmpty() ? null : params.toSingleValueMap());

        // 如Body不为空,则将body内容加入日志
        var length = request.getHeaders().getContentLength();
        if (length > 0 && length <= MAX_LOG_BODY_BYTES) {
            return readBody(exchange, chain, log);
        }

        if (length > MAX_LOG_BODY_BYTES) {
            log.setBodyLength((int) MAX_LOG_BODY_BYTES);
            log.setBody("[body too large, skipped]");
        }

        logger.info(log.toString());
        return chain.filter(exchange);
    }

    /**
     * 输出请求体
     *
     * @param exchange ServerWebExchange
     * @param chain    GatewayFilterChain
     * @param log      日志DTO
     * @return Mono
     */
    private Mono<Void> readBody(ServerWebExchange exchange, WebFilterChain chain, LogDto log) {
        var originalBody = exchange.getRequest().getBody();
        return DataBufferUtils.join(originalBody).flatMap(dataBuffer -> {
            var bytes = new byte[dataBuffer.readableByteCount()];
            dataBuffer.read(bytes);
            DataBufferUtils.release(dataBuffer);

            var body = new String(bytes, StandardCharsets.UTF_8).trim();
            if (body.startsWith("[")) {
                var list = Json.toList(body, Object.class);
                log.setBody(list != null ? list : body);
            } else if (body.startsWith("{")) {
                Map obj = Json.toMap(body);
                log.setBody(obj != null ? obj : body);
            } else {
                log.setBody(body);
            }
            log.setBodyLength(body.length());
            logger.info(log.toString());

            ServerHttpRequest mutatedRequest = new ServerHttpRequestDecorator(exchange.getRequest()) {
                @Override
                public Flux<DataBuffer> getBody() {
                    return Flux.defer(() -> {
                        var buffer = exchange.getResponse().bufferFactory().wrap(bytes);
                        return Flux.just(buffer);
                    });
                }
            };
            var mutatedExchange = exchange.mutate().request(mutatedRequest).build();
            return chain.filter(mutatedExchange);
        });
    }

    /**
     * 获取过滤器序号
     *
     * @return 过滤器序号
     */
    @Override
    public int getOrder() {
        return 0;
    }

    /**
     * 获取客户端IP
     *
     * @param request 请求
     * @return 客户端IP
     */
    private String getIp(ServerHttpRequest request) {
        var address = request.getRemoteAddress();
        var direct = address == null || address.getAddress() == null ? null : address.getAddress().getHostAddress();
        if (Util.isNotEmpty(direct)) {
            return direct;
        }

        var xff = request.getHeaders().getFirst("X-Forwarded-For");
        if (Util.isNotEmpty(xff)) {
            var parts = xff.split(",");
            return parts[parts.length - 1].trim();
        }

        return direct;
    }
}
