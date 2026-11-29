package com.herc.clsnews.source;

import com.herc.clsnews.model.RawItem;

import java.util.List;

public interface NewsSource {

    List<RawItem> fetch() throws Exception;

    String name();
}
