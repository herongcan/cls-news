package com.herc.clsnews.agent;

public final class Steps {

    private Steps() {
    }

    public static Step citeLike(int valid, int stripped) {
        if (stripped > 0) {
            return new Step("cite", "引用校验", "剔掉 " + stripped + " 个", "有效 " + valid + " 个");
        }
        return Step.of("cite", "引用校验", "有效 " + valid + " 个");
    }
}
