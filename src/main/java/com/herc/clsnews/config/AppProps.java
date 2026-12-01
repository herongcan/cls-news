package com.herc.clsnews.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProps {

    private String source = "cls-api";
    private long intervalMs = 90_000;
    private long initialDelayMs = 1_500;

    private final Display display = new Display();
    private final Analysis analysis = new Analysis();
    private final Agent agent = new Agent();
    private final Http http = new Http();
    private final Security security = new Security();
    private final Rag rag = new Rag();

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public long getIntervalMs() { return intervalMs; }
    public void setIntervalMs(long intervalMs) { this.intervalMs = intervalMs; }

    public long getInitialDelayMs() { return initialDelayMs; }
    public void setInitialDelayMs(long initialDelayMs) { this.initialDelayMs = initialDelayMs; }

    public Display getDisplay() { return display; }
    public Analysis getAnalysis() { return analysis; }
    public Agent getAgent() { return agent; }
    public Http getHttp() { return http; }
    public Security getSecurity() { return security; }
    public Rag getRag() { return rag; }

    public static class Agent {
        private boolean enabled = true;
        private int dailyCap = 100;
        private int guestDailyCap = 5;
        // 每天最多「发起」几次，含失败。dailyCap 数成功、管体验；这个数尝试、管账单
        private int dailyAttemptCap = 300;
        // 同时进行的问答数，0 = 不限
        private int maxConcurrent = 4;
        private int maxTokensOut = 8_000;
        private int timeoutMs = 60_000;
        private double temperature = 0.2;
        private String model = "";
        private String baseUrl = "";
        private String provider = "deepseek";
        private boolean supportsTools = true;
        private boolean supportsStream = true;
        private boolean supportsStreamUsage = true;
        private int contextWindow = 128_000;
        private boolean probeOnStart = false;
        private String apiKey = "";
        private String modelClient = "spring-ai";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getDailyCap() { return dailyCap; }
        public void setDailyCap(int dailyCap) { this.dailyCap = dailyCap; }
        public int getGuestDailyCap() { return guestDailyCap; }
        public void setGuestDailyCap(int v) { this.guestDailyCap = v; }
        public int getDailyAttemptCap() { return dailyAttemptCap; }
        public void setDailyAttemptCap(int v) { this.dailyAttemptCap = v; }
        public int getMaxConcurrent() { return maxConcurrent; }
        public void setMaxConcurrent(int v) { this.maxConcurrent = v; }
        public int getMaxTokensOut() { return maxTokensOut; }
        public void setMaxTokensOut(int v) { this.maxTokensOut = v; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int v) { this.timeoutMs = v; }
        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public boolean isSupportsTools() { return supportsTools; }
        public void setSupportsTools(boolean v) { this.supportsTools = v; }
        public boolean isSupportsStream() { return supportsStream; }
        public void setSupportsStream(boolean v) { this.supportsStream = v; }
        public boolean isSupportsStreamUsage() { return supportsStreamUsage; }
        public void setSupportsStreamUsage(boolean v) { this.supportsStreamUsage = v; }
        public int getContextWindow() { return contextWindow; }
        public void setContextWindow(int v) { this.contextWindow = v; }
        public boolean isProbeOnStart() { return probeOnStart; }
        public void setProbeOnStart(boolean v) { this.probeOnStart = v; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double v) { this.temperature = v; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModelClient() { return modelClient; }
        public void setModelClient(String v) { this.modelClient = v; }
    }

    public static class Security {
        private boolean enabled = false;
        private String username = "admin";
        private String password = "";
        private String[] permitPaths = {"/healthz"};
        private String readOnly = "";
        private String guest = "";
        private int guestDailyCap = 10;
        private boolean trustForwardedHeaders = false;

        private java.time.Duration tokenAccessTtl = java.time.Duration.ofMinutes(30);
        private java.time.Duration tokenRefreshTtl = java.time.Duration.ofDays(7);

        private int loginMaxFails = 5;
        private java.time.Duration loginLock = java.time.Duration.ofMinutes(15);
        private java.time.Duration loginFailDelay = java.time.Duration.ofMillis(200);
        private java.time.Duration loginMaxDelay = java.time.Duration.ofSeconds(2);

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String[] getPermitPaths() { return permitPaths; }
        public void setPermitPaths(String[] permitPaths) { this.permitPaths = permitPaths; }
        public String getReadOnly() { return readOnly; }
        public void setReadOnly(String readOnly) { this.readOnly = readOnly; }
        public String getGuest() { return guest; }
        public void setGuest(String guest) { this.guest = guest; }
        public int getGuestDailyCap() { return guestDailyCap; }
        public void setGuestDailyCap(int guestDailyCap) { this.guestDailyCap = guestDailyCap; }
        public boolean isTrustForwardedHeaders() { return trustForwardedHeaders; }
        public void setTrustForwardedHeaders(boolean v) { this.trustForwardedHeaders = v; }
        public java.time.Duration getTokenAccessTtl() { return tokenAccessTtl; }
        public void setTokenAccessTtl(java.time.Duration d) { this.tokenAccessTtl = d; }
        public java.time.Duration getTokenRefreshTtl() { return tokenRefreshTtl; }
        public void setTokenRefreshTtl(java.time.Duration d) { this.tokenRefreshTtl = d; }
        public int getLoginMaxFails() { return loginMaxFails; }
        public void setLoginMaxFails(int v) { this.loginMaxFails = v; }
        public java.time.Duration getLoginLock() { return loginLock; }
        public void setLoginLock(java.time.Duration d) { this.loginLock = d; }
        public java.time.Duration getLoginFailDelay() { return loginFailDelay; }
        public void setLoginFailDelay(java.time.Duration d) { this.loginFailDelay = d; }
        public java.time.Duration getLoginMaxDelay() { return loginMaxDelay; }
        public void setLoginMaxDelay(java.time.Duration d) { this.loginMaxDelay = d; }
    }

    public static class Display {
        private boolean fulltext = true;
        public boolean isFulltext() { return fulltext; }
        public void setFulltext(boolean fulltext) { this.fulltext = fulltext; }
    }

    public static class Analysis {
        private boolean enabled = false;
        private boolean auto = false;
        private String provider = "stub";
        private int dailyCap = 300;
        private String apiKey = "";
        private String baseUrl = "https://api.deepseek.com";
        private String model = "deepseek-flash";
        private int timeoutMs = 30_000;
        private double temperature = 0.2;
        private int maxTokens = 2000;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isAuto() { return auto; }
        public void setAuto(boolean auto) { this.auto = auto; }
        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public int getDailyCap() { return dailyCap; }
        public void setDailyCap(int dailyCap) { this.dailyCap = dailyCap; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
    }

    public static class Http {
        private int timeoutMs = 12_000;
        private String userAgent;
        private String referer;
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public String getUserAgent() { return userAgent; }
        public void setUserAgent(String userAgent) { this.userAgent = userAgent; }
        public String getReferer() { return referer; }
        public void setReferer(String referer) { this.referer = referer; }
    }

    public static class Rag {
        private boolean indexEnabled = false;
        // 默认开：前端搜索默认语义，关掉等于每次搜索先吃一次 503 再降级
        private boolean searchEnabled = true;
        private long indexIntervalMs = 60_000;
        private int batchSize = 16;
        private int defaultDays = 180;
        private int topK = 20;
        private double minScore = 0.45;
        private int searchPerMinute = 30;
        private int searchGlobalPerMinute = 120;
        private final Embedding embedding = new Embedding();

        public boolean isIndexEnabled() { return indexEnabled; }
        public void setIndexEnabled(boolean v) { this.indexEnabled = v; }
        public boolean isSearchEnabled() { return searchEnabled; }
        public void setSearchEnabled(boolean v) { this.searchEnabled = v; }
        public long getIndexIntervalMs() { return indexIntervalMs; }
        public void setIndexIntervalMs(long v) { this.indexIntervalMs = v; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int v) { this.batchSize = v; }
        public int getDefaultDays() { return defaultDays; }
        public void setDefaultDays(int v) { this.defaultDays = v; }
        public int getTopK() { return topK; }
        public void setTopK(int v) { this.topK = v; }
        public double getMinScore() { return minScore; }
        public void setMinScore(double v) { this.minScore = v; }
        public int getSearchPerMinute() { return searchPerMinute; }
        public void setSearchPerMinute(int v) { this.searchPerMinute = v; }
        public int getSearchGlobalPerMinute() { return searchGlobalPerMinute; }
        public void setSearchGlobalPerMinute(int v) { this.searchGlobalPerMinute = v; }
        public Embedding getEmbedding() { return embedding; }

        public static class Embedding {
            private String baseUrl = "https://api.siliconflow.cn";
            private String apiKey = "";
            private String model = "BAAI/bge-m3";
            private int dimensions = 1024;
            private String indexVersion = "bge-m3-1024-v1";
            private int timeoutMs = 15_000;

            public String getBaseUrl() { return baseUrl; }
            public void setBaseUrl(String v) { this.baseUrl = v; }
            public String getApiKey() { return apiKey; }
            public void setApiKey(String v) { this.apiKey = v; }
            public String getModel() { return model; }
            public void setModel(String v) { this.model = v; }
            public int getDimensions() { return dimensions; }
            public void setDimensions(int v) { this.dimensions = v; }
            public String getIndexVersion() { return indexVersion; }
            public void setIndexVersion(String v) { this.indexVersion = v; }
            public int getTimeoutMs() { return timeoutMs; }
            public void setTimeoutMs(int v) { this.timeoutMs = v; }
        }
    }
}
