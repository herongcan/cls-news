package com.herc.clsnews.web;

public final class UserAgent {

    private UserAgent() {
    }

    public record Info(String device, String os, String browser) {
    }

    private static final Info UNKNOWN = new Info("unknown", "unknown", "unknown");

    private static final String[] BOT_MARKS = {
            "bot/", "bot;", "crawler", "spider", "curl/", "wget/", "python-requests",
            "headless", "zgrab", "zmap", "scan", "monitor", "uptime", "httpclient",
            "censys", "shodan", "nmap", "masscan", "nuclei", "nikto", "sqlmap",
            "acunetix", "nessus", "netsparker", "gobuster", "dirbuster",
            "internet-measurement", "netcraft", "leakix",
            "googlebot", "bingbot", "yandexbot", "duckduckbot", "baiduspider",
            "bytespider", "petalbot", "applebot", "ahrefsbot", "semrushbot",
            "mj12bot", "dotbot", "facebookexternalhit"
    };

    public static Info parse(String ua) {
        if (ua == null || ua.isBlank()) {
            return UNKNOWN;
        }
        String s = ua.toLowerCase();

        if (isBot(s)) {
            return new Info("bot", "bot", "bot");
        }

        String device = device(s);
        return new Info(device, os(s), browser(s, device));
    }

    private static boolean isBot(String s) {
        for (String m : BOT_MARKS) {
            if (s.contains(m)) {
                return true;
            }
        }
        return false;
    }

    private static String device(String s) {
        if (s.contains("micromessenger")) {
            return "wechat";
        }
        if (s.contains("wxwork")) {
            return "wecom";
        }
        // QQ 内置浏览器的 UA 尾巴是 " QQ/8.x"，加斜杠避免命中普通字符串
        if (s.contains(" qq/")) {
            return "qq";
        }
        if (s.contains("ipad") || s.contains("tablet")) {
            return "tablet";
        }
        if (s.contains("mobile") || s.contains("android") || s.contains("iphone")) {
            return "mobile";
        }
        return "desktop";
    }

    private static String os(String s) {
        // iOS 必须在 macOS 之前判：iPad 的 UA 里有 "Macintosh"
        if (s.contains("iphone") || s.contains("ipad") || s.contains("ios")) {
            return "ios";
        }
        if (s.contains("android")) {
            return "android";
        }
        if (s.contains("windows")) {
            return "windows";
        }
        if (s.contains("mac os") || s.contains("macintosh")) {
            return "macos";
        }
        if (s.contains("linux")) {
            return "linux";
        }
        return "unknown";
    }

    private static String browser(String s, String device) {
        // 微信用的是自己内核，报 Chrome 只是兼容标记，对外统一说 wechat
        if ("wechat".equals(device) || "wecom".equals(device) || "qq".equals(device)) {
            return "wechat";
        }
        // 从专到泛：Edge 的 UA 含 Chrome，Chrome 的含 Safari
        if (s.contains("edg/") || s.contains("edga/") || s.contains("edgios/")) {
            return "edge";
        }
        if (s.contains("firefox")) {
            return "firefox";
        }
        if (s.contains("chrome") || s.contains("crios")) {
            return "chrome";
        }
        if (s.contains("safari")) {
            return "safari";
        }
        return "unknown";
    }
}
