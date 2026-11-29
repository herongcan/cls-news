package com.herc.clsnews.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;

public final class LlmCredential {

    public static final String ENV = "DEEPSEEK_API_KEY";

    private LlmCredential() {
    }

    public record Resolved(String value, String source) {
        public boolean present() {
            return value != null && !value.isBlank();
        }
    }

    public static Resolved find(String configKey, String baseUrl, ObjectMapper mapper) {
        if (configKey != null && !configKey.isBlank()) {
            return new Resolved(configKey.trim(), "application.yml");
        }
        String env = System.getenv(ENV);
        if (env != null && !env.isBlank()) {
            return new Resolved(env.trim(), "环境变量 " + ENV);
        }
        if (baseUrl == null || !baseUrl.contains("deepseek")) {
            // 换了中转站还去读 auth.json，等于把 DeepSeek 官方 key 发给第三方
            return null;
        }
        Path auth = Path.of(System.getProperty("user.home"), ".codex", "auth.json");
        if (!Files.isReadable(auth)) {
            return null;
        }
        try {
            JsonNode n = mapper.readTree(Files.readString(auth));
            String k = n.path("OPENAI_API_KEY").asText("");
            if (k.startsWith("sk-")) {
                return new Resolved(k.trim(), auth.toString());
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    public static String mask(String key) {
        if (key == null || key.length() < 12) {
            return "***";
        }
        return key.substring(0, 6) + "…" + key.substring(key.length() - 4);
    }

    public static String hint() {
        return """
                没有找到 API key。三选一：
                  1) 启动时加 --app.analysis.api-key=sk-xxx
                  2) export DEEPSEEK_API_KEY=sk-xxx
                  3) 保证 ~/.codex/auth.json 里有 OPENAI_API_KEY（且 base-url 指向 deepseek）""";
    }
}
