package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import jakarta.servlet.http.HttpServletRequest;

public final class Roles {

    private Roles() {
    }

    public static String of(HttpServletRequest req) {
        Object r = req.getAttribute(BasicAuthFilter.ROLE_ATTR);
        return r == null ? BasicAuthFilter.ROLE_RW : String.valueOf(r);
    }

    public static Integer capOf(String role, AppProps props) {
        return BasicAuthFilter.ROLE_GUEST.equals(role) ? props.getSecurity().getGuestDailyCap() : null;
    }

    // 问答与单条分析额度分开：agent 一次多轮工具调用，单价高一个数量级，两处上限本就不同
    public static Integer agentCapOf(String role, AppProps props) {
        return BasicAuthFilter.ROLE_GUEST.equals(role) ? props.getAgent().getGuestDailyCap() : null;
    }

    public static String quotaActor(String role) {
        return BasicAuthFilter.ROLE_GUEST.equals(role) ? role : null;
    }

    /**
     * 页面上显示的「上限」：游客拿自己的额度，其余角色拿全站额度。
     *
     * <p>与 {@link #capOf} 的区别是它一定返回数字 —— {@code capOf} 返回 null 表示「这个角色
     * 没有独立额度」，而展示层需要给一个具体数字，所以由调用方补上全站值作缺省。
     */
    public static int effectiveCap(String role, AppProps props, int fallback) {
        Integer own = capOf(role, props);
        return own == null ? fallback : own;
    }
}
