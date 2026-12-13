package com.insight.gateway.common;

import com.insight.utils.pojo.base.Reply;

/**
 * @author 作者
 * @date 2017年9月5日
 * @remark Reply帮助类
 */
public final class ReplyHelper {

    /**
     * 请求成功
     *
     * @return Reply
     */
    public static Reply success() {
        var reply = new Reply();
        reply.setCode(200);
        reply.setMessage("请求成功");

        return reply;
    }

    /**
     * 服务端错误
     *
     * @param requestId 请求ID
     * @param msg       消息
     * @return Reply
     */
    public static Reply fail(String requestId, String msg) {
        var reply = new Reply();
        reply.setCode(400);
        reply.setMessage(msg);
        reply.setOption(requestId);

        return reply;
    }

    /**
     * 未授权
     *
     * @param requestId 请求ID
     * @return Reply
     */
    public static Reply noAuth(String requestId) {
        var reply = new Reply();
        reply.setCode(403);
        reply.setMessage("未授权");
        reply.setOption(requestId);

        return reply;
    }

    /**
     * 禁止访问
     *
     * @param requestId 请求ID
     * @return Reply
     */
    public static Reply forbid(String requestId) {
        var reply = new Reply();
        reply.setCode(413);
        reply.setMessage("账户被禁止使用");
        reply.setOption(requestId);

        return reply;
    }

    /**
     * 非法token
     *
     * @param requestId 请求ID
     * @return Reply
     */
    public static Reply invalidToken(String requestId) {
        var reply = new Reply();
        reply.setCode(421);
        reply.setMessage("无效凭证");
        reply.setOption(requestId);

        return reply;
    }

    /**
     * token过期
     *
     * @param requestId 请求ID
     * @return Reply
     */
    public static Reply expiredToken(String requestId) {
        var reply = new Reply();
        reply.setCode(422);
        reply.setMessage("凭证过期，需刷新");
        reply.setOption(requestId);

        return reply;
    }

    /**
     * 请求过于频繁
     *
     * @param requestId 请求ID
     * @return Reply
     */
    public static Reply tooOften(String requestId) {
        var reply = new Reply();
        reply.setCode(490);
        reply.setMessage("您请求过于频繁，请稍后重试！");
        reply.setOption(requestId);

        return reply;
    }

    /**
     * 请求过于频繁
     *
     * @param requestId 请求ID
     * @param msg       错误消息
     * @return Reply
     */
    public static Reply tooOften(String requestId, String msg) {
        var reply = new Reply();
        reply.setCode(490);
        reply.setMessage(msg);
        reply.setOption(requestId);

        return reply;
    }
}
