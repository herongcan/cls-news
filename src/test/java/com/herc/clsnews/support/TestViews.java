package com.herc.clsnews.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.read.NewsViewFactory;

/**
 * 读模型的测试构造器。
 *
 * <p>默认给 {@code display.fulltext=true}（与 {@code application.yml} 一致），
 * 需要验证「关全文时正文被截断」的用例显式用 {@link #preview()} —— 别让一个隐式默认值
 * 决定断言里该出现 60 字还是全文。
 */
public final class TestViews {

    private TestViews() {
    }

    public static NewsViewFactory factory() {
        return new NewsViewFactory(new ObjectMapper(), new AppProps());
    }

    /** {@code app.display.fulltext=false}：正文截到 60 字。 */
    public static NewsViewFactory preview() {
        AppProps props = new AppProps();
        props.getDisplay().setFulltext(false);
        return new NewsViewFactory(new ObjectMapper(), props);
    }
}
