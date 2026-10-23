package com.insight.gateway.filter;

import com.insight.gateway.common.ReplyHelper;
import com.insight.gateway.common.Verify;
import com.insight.utils.DateTime;
import com.insight.utils.EnvUtil;
import com.insight.utils.Json;
import com.insight.utils.Util;
import com.insight.utils.http.HttpClient;
import com.insight.utils.pojo.auth.InterfaceDto;
import com.insight.utils.pojo.auth.LoginInfo;
import com.insight.utils.pojo.base.Reply;
import com.insight.utils.redis.HashOps;
import com.insight.utils.redis.KeyOps;
import com.insight.utils.redis.StringOps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 身份验证及鉴权过滤器
 *
 * @author 宣炳刚
 * @date 2019-08-29
 */
@Component
public class AuthFilter implements WebFilter, Ordered {
    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);

    /** 接口配置缓存刷新间隔（秒） */
    private static final long CONFIG_REFRESH_INTERVAL_SECONDS = 300;
    /** 接口配置刷新失败后的重试间隔（秒） */
    private static final long CONFIG_REFRESH_RETRY_SECONDS = 10;

    /** 路径变量匹配：32 位十六进制 ID 或 1~19 位数字 ID，要求完整路径段 */
    private static final Pattern PATH_VAR_PATTERN =
            Pattern.compile("/([0-9a-fA-F]{32}|[0-9]{1,19})(?=/|$)");

    private final EnvUtil env;

    /**
     * 下一次允许刷新接口配置的时间。
     * 仅此字段是跨请求共享状态，使用 volatile + 双重检查保证可见性与互斥。
     */
    private volatile LocalDateTime nextRefreshTime;

    public AuthFilter(EnvUtil env) {
        this.env = env;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String requestId = exchange.getRequest().getHeaders().getFirst("requestId");

        // 阻塞式 Redis / HttpClient 调用统一放到 boundedElastic，避免阻塞 Netty 事件循环
        Mono<AuthResult> authMono = Mono.fromCallable(() -> doAuth(exchange))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    log.error("鉴权过滤器异常, requestId={}", requestId, e);
                    return Mono.just(AuthResult.fail(
                            ReplyHelper.fail(requestId, "服务器内部错误"),
                            requestId,
                            HttpStatus.INTERNAL_SERVER_ERROR));
                });

        return authMono.flatMap(result -> {
            if (!result.pass()) {
                return writeError(exchange, result.reply(), result.requestId(), result.status());
            }

            ServerWebExchange mutated = exchange;
            if (result.loginInfo() != null) {
                ServerHttpRequest request = exchange.getRequest().mutate()
                        .header("loginInfo", Json.toBase64(result.loginInfo()))
                        .build();
                mutated = exchange.mutate().request(request).build();
                // 同时放入 attributes，供下游 Filter / Controller 使用，避免只依赖 Header
                mutated.getAttributes().put("loginInfo", result.loginInfo());
            }

            mutated.getAttributes().put("logResult", result.logResult());
            return chain.filter(mutated);
        });
    }

    /**
     * 执行鉴权逻辑，所有请求级状态均为局部变量。
     */
    private AuthResult doAuth(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        HttpHeaders headers = request.getHeaders();
        String fingerprint = headers.getFirst("fingerprint");
        String requestId = headers.getFirst("requestId");
        HttpMethod method = request.getMethod();
        String path = request.getPath().value();
        String key = method + ":" + path;

        InterfaceDto config = getConfig(method, path);
        if (config == null) {
            return AuthResult.fail(ReplyHelper.fail(requestId, "不存在的URL: " + key),
                    requestId, HttpStatus.NOT_FOUND);
        }

        // 1. 接口限流
        if (Boolean.TRUE.equals(config.getLimit())) {
            String limitKey = Util.md5((fingerprint == null ? "" : fingerprint) + "|" + key);
            Reply limited = isGapLimited(config, limitKey, requestId);
            if (limited != null) {
                return AuthResult.fail(limited, requestId, HttpStatus.TOO_MANY_REQUESTS);
            }
            limited = isCycleLimited(config, limitKey, requestId);
            if (limited != null) {
                return AuthResult.fail(limited, requestId, HttpStatus.TOO_MANY_REQUESTS);
            }
        }

        boolean needVerify = Boolean.TRUE.equals(config.getVerify());
        boolean needToken = Boolean.TRUE.equals(config.getNeedToken());
        LoginInfo loginInfo = null;

        // 2. 需要鉴权或需要 SubmitToken 的场景，都必须先认证拿到当前用户
        if (needVerify || needToken) {
            String token = headers.getFirst("Authorization");
            if (Util.isEmpty(token)) {
                return AuthResult.fail(ReplyHelper.invalidToken(requestId), requestId, HttpStatus.UNAUTHORIZED);
            }

            Verify verify = new Verify(requestId, env, token, fingerprint);
            Reply verifyReply = verify.compare(config.getAuthCode());
            if (verifyReply == null || !Boolean.TRUE.equals(verifyReply.getSuccess())) {
                return AuthResult.fail(
                        verifyReply != null ? verifyReply : ReplyHelper.invalidToken(requestId),
                        requestId, HttpStatus.UNAUTHORIZED);
            }

            loginInfo = verify.getLoinInfo();
            if (loginInfo == null || loginInfo.getId() == null) {
                return AuthResult.fail(ReplyHelper.invalidToken(requestId), requestId, HttpStatus.UNAUTHORIZED);
            }
        }

        // 3. SubmitToken 校验：放在认证之后，使用当前请求的 loginInfo
        if (needToken) {
            String redisKey = "SubmitToken:" + Util.md5(loginInfo.getId() + ":" + key);
            String submitToken = headers.getFirst("SubmitToken");
            String id = StringOps.get(redisKey);
            if (Util.isEmpty(id) || !id.equals(submitToken)) {
                return AuthResult.fail(ReplyHelper.fail(requestId, "SubmitToken不存在"),
                        requestId, HttpStatus.BAD_REQUEST);
            }
            KeyOps.delete(redisKey);
        }

        // 4. 放行（公共接口 loginInfo 可能为 null，私有接口一定非空）
        return AuthResult.pass(requestId, loginInfo, Boolean.TRUE.equals(config.getLogResult()));
    }

    /**
     * 间隔限流。
     *
     * @return 被限流时返回 Reply，放行返回 null
     */
    private Reply isGapLimited(InterfaceDto config, String limitKey, String requestId) {
        long gap = parseLong(config.getLimitGap());
        if (gap <= 0) {
            return null;
        }

        String key = "Surplus:" + limitKey;
        String now = DateTime.formatCurrentTime();

        // SET NX EX：原子占位，首次直接放行
        if (StringOps.setIfAbsent(key, now, (int) gap)) {
            return null;
        }

        String value = StringOps.get(key);
        if (Util.isEmpty(value)) {
            // 恰好过期，重新占位
            StringOps.setIfAbsent(key, now, (int) gap);
            return null;
        }

        LocalDateTime time;
        try {
            time = DateTime.parseDateTime(value);
        } catch (Exception e) {
            // 脏数据，重置并放行
            StringOps.set(key, now, gap);
            return null;
        }

        if (time != null && LocalDateTime.now().isBefore(time.plusSeconds(gap))) {
            // 被限流时不重置 TTL，避免攻击者持续请求导致合法用户被永久锁定
            return ReplyHelper.tooOften(requestId, config.getMessage());
        }

        StringOps.set(key, now, gap);
        return null;
    }

    /**
     * 周期限流。
     *
     * @return 被限流时返回 Reply，放行返回 null
     */
    private Reply isCycleLimited(InterfaceDto config, String limitKey, String requestId) {
        long cycle = parseLong(config.getLimitCycle());
        long max = parseLong(config.getLimitMax());
        if (cycle <= 0 || max <= 0) {
            return null;
        }

        String key = "Limit:" + limitKey;

        // INCR 原子自增，避免 hasKey/get/set 并发丢失更新
        long count = StringOps.increment(key);
        if (count == 1) {
            // 仅在首次设置 TTL，后续自增不能重置过期时间
            KeyOps.setExpire(key, cycle, TimeUnit.SECONDS);
        }

        // 使用 > 保证恰好 max 次放行（原逻辑为多放行一次）
        if (count > max) {
            return ReplyHelper.tooOften(requestId, config.getMessage());
        }
        return null;
    }

    /**
     * 写错误响应，并根据错误类型设置 HTTP 状态码。
     */
    private Mono<Void> writeError(ServerWebExchange exchange, Reply reply, String requestId, HttpStatus status) {
        reply.setOption(requestId);
        byte[] data = Json.toJson(reply).getBytes(StandardCharsets.UTF_8);

        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().setDate(System.currentTimeMillis());

        DataBuffer buffer = response.bufferFactory().wrap(data);
        return response.writeWith(Mono.just(buffer));
    }

    /**
     * 获取接口配置。缓存缺失时触发刷新，刷新失败短退避重试。
     */
    private InterfaceDto getConfig(HttpMethod method, String uri) {
        String key = "Config:Interface";
        String hash = Util.md5(method.name() + ":" + normalizeUrl(uri));

        InterfaceDto config = HashOps.get(key, hash, InterfaceDto.class);
        if (config != null) {
            return config;
        }

        refreshInterfaceCache();
        return HashOps.get(key, hash, InterfaceDto.class);
    }

    /**
     * 刷新接口配置。使用 nextRefreshTime 控制刷新频率，失败后短退避重试。
     */
    private void refreshInterfaceCache() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = nextRefreshTime;
        if (next != null && now.isBefore(next)) {
            return;
        }

        synchronized (this) {
            now = LocalDateTime.now();
            next = nextRefreshTime;
            if (next != null && now.isBefore(next)) {
                return;
            }

            String url = env.getValue("insight.loadInterface");
            if (Util.isEmpty(url)) {
                log.warn("未配置 insight.loadInterface，跳过接口配置刷新");
                nextRefreshTime = now.plusSeconds(CONFIG_REFRESH_RETRY_SECONDS);
                return;
            }

            try {
                HttpClient.get(url);
                nextRefreshTime = LocalDateTime.now().plusSeconds(CONFIG_REFRESH_INTERVAL_SECONDS);
            } catch (Exception e) {
                log.error("刷新接口配置失败", e);
                nextRefreshTime = LocalDateTime.now().plusSeconds(CONFIG_REFRESH_RETRY_SECONDS);
            }
        }
    }

    /**
     * 将路径中的 ID 段规范化为 {}，要求完整路径段匹配，且兼容大写十六进制。
     */
    private String normalizeUrl(String uri) {
        return PATH_VAR_PATTERN.matcher(uri).replaceAll("/{}");
    }

    private long parseLong(Object value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    @Override
    public int getOrder() {
        // 注意：需确认与 CorsWebFilter 的顺序，避免 OPTIONS 预检被提前拦截
        return 1;
    }

    /**
     * 鉴权结果。使用 record 需要 Java 16+；若项目版本较低，请改为普通静态内部类。
     */
    private record AuthResult(
            boolean pass,
            Reply reply,
            String requestId,
            LoginInfo loginInfo,
            boolean logResult,
            HttpStatus status) {

        static AuthResult fail(Reply reply, String requestId, HttpStatus status) {
            return new AuthResult(false, reply, requestId, null, false, status);
        }

        static AuthResult pass(String requestId, LoginInfo loginInfo, boolean logResult) {
            return new AuthResult(true, null, requestId, loginInfo, logResult, HttpStatus.OK);
        }
    }
}