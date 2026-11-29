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

    public static String quotaActor(String role) {
        return BasicAuthFilter.ROLE_GUEST.equals(role) ? role : null;
    }
}
