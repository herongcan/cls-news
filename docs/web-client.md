# 前端（uni-app）约定：流式、列表、搜索浮层

同一份代码编 H5 与微信小程序，`web/src` 下。差异集中在两处：流式取字节、和输入框。

## 一、流式：两套取字节，一套解帧

`api/sse.ts`，`POST` 走 SSE（`EventSource` 只能 GET、带不了 body 和 `Authorization`，所以自己解字节流）。

| 端 | 取 chunk 的方式 |
|---|---|
| H5 | `fetch` + `ReadableStream` |
| 小程序 | `uni.request({ enableChunked: true })` + `onChunkReceived` |

`enableChunked` 没有跨端等价物，这一步抽不掉；拿到 chunk **之后**的解码与解帧是共用的。

### 必须带着残字节解码（`utf8Stream`）

一个汉字 3 字节，浏览器完全可能在第 2 个字节处切断。按 chunk 各自解码会得到半个字符、拼成乱码。所以解码器保存上次未消费的字节，下次拼上再解。

这也是这里不用 `TextDecoder` 的原因：小程序基础库并非每个版本都有它，而这段逻辑不到 30 行。

### 解帧（`splitFrames` / `parseFrame`）

按空行切帧，**没切完的尾巴要留在 buffer 里**等下一块，否则一个事件被拆在两次回调之间就丢了。

事件类型：`open` / `step` / `reasoning` / `delta` / `done` / `error`。

- `delta` 是回答正文增量，`reasoning` 是模型思考增量，**必须分开推**：混用一个口子，「不想展示思考但要展示正文」就只能靠约定去猜这段属于哪一类。
- `delta` / `reasoning` 的 payload 同时兼容裸文本与 `{"t": "..."}` 两种帧（后端换过封装格式）。

## 二、列表：两个方向、两种游标

`composables/useNewsFeed.ts`

| 常量 | 值 | 作用 |
|---|---|---|
| `PAGE` | 10 | 下拉加载每页条数 |
| `REFRESH_MS` | 30000 | 顶部增量轮询间隔 |
| `REFRESH_LIMIT` | 50 | 每次增量拉取条数 |
| `REFRESH_ROUNDS` | 5 | 一次轮询最多追几页 |
| `POLL_INTERVAL` / `POLL_MAX` | 3000 / 20 | 分析状态的短轮询 |

- 向下翻页用 `before`（上一页最后一条的 id）；向上增量用 `nextSince`。两者是不同字段，别混用。
- **游标只在条目真的并进列表后才提交**。边追边提交会丢条：第三轮网络断了，游标已推进到第二轮末尾，而那批还在 `fresh` 里没进列表，下次从新游标开始就再也回不来。
- **`pulling` 锁**：上一轮还在飞就跳过这一轮。没有它，定时器每 30 秒叠一个，登录成功后一起唤醒，同一段数据会被并发拉好几遍。
- **跨轮收集、最后一次性反转**（`fresh.reverse().concat`）：分轮反转会把轮次顺序也翻掉。
- **搜索模式下不插队**：新条目不属于这次搜索，插进来会让人以为关键词匹配错了。
- 静默轮询失败不弹提示，网络抖一下就红字比不刷新更烦人。

## 三、搜索：图标按钮 + 悬浮浮层

原来常驻一行搜索条占掉列表上方近 60px，而它是低频操作。现在顶栏一个放大镜，点开才出现浮层。

`pages/index/index.vue`

- **图标用 CSS 画**（圆 + 45° 柄），不用字体图标：字形在 H5 与小程序两端渲染不一致，同字号下小程序会偏粗偏大。
- **浮层 `min-height` 取顶栏实测高度**（`uni.createSelectorQuery().select('.hd')`），不写死像素。窄屏上「已收录 / 今日访客 / 今日调用」会折成两行，64px 能变成 104px，写死的话第二行按钮会从浮层下沿露出来。
- **不加全屏遮罩**：列表要能一边看结果一边滚，遮罩会把「点空白关闭」变成唯一出口。
- **关闭不清关键词**：浮层只是收起输入框，过滤结果继续留在列表上。
- **关闭时把防抖里压着的那次输入当场结算**（`closeSearch` 里先 `search(kwInput)`），否则关了浮层列表还是全量。
- 桌面端 `Esc` 收起。
- **输入框字号 16px**：低于这个值 iOS Safari 会自动放大整页且不缩回。
- 搜索图标在有生效关键词时点亮（`.icbtn.on`）：列表正被过滤着，入口不能和平时长得一样。

## 四、自由问答窗口

`components/AgentChat.vue`

- 抽屉式历史会话：`GET /api/agent/threads`（首问当标题 + 轮数），点进去 `GET /api/agent/threads/{id}` 还原问答对。
- 步骤一律**追加**，不按 `k` 覆盖：`tool` 步骤每轮都是同一个 `k`，按 `k` 覆盖会只剩最后一次，看起来像只查了一次。
- `.chat` 必须写 `box-sizing: border-box`：少了它，414px 宽屏右侧 40px 会被裁掉，而抽屉的「返回」正好在那。
- 面板本体用 `--glass-sheet`（暗 0.48 / 亮 0.66）+ `blur(34px) saturate(230%)`，顶部叠一道白色渐变当高光；抽屉仍用 `--glass-solid`——抽屉里全是可读小字，透过去就看不清了。
- 下拉关闭只写 `transform: translateY()`：拖拽中改 height 会让整棵子树每帧重排。判定为位移 > 110px，或位移 > 40px 且速度 > 0.55px/ms，其余情况 260ms 回弹；拖动同时把背景压暗到最多 18%。
- 小程序没有可靠的 `:active`，横杠按下态靠 `:class="{ on: dragging }"` 驱动。`backdrop-filter` 只在部分机型生效，失效时退化为半透明底色，所以 alpha 不要低于 0.45。

## 五、构建与产物

```
npm run type-check   # vue-tsc
npm run build:h5
npm run build:mp     # 输出 dist/build/mp-weixin
npm run sync:jar     # 同步到 src/main/resources/static
```

`src/main/resources/static` 是**入库的构建产物**，改完前端必须跑 `build:h5` + `sync:jar`，否则 jar 里还是旧页面。

## 六、截图/调试踩过的坑

用 iframe 承载首页截图时，`vw/vh` 会按 iframe 尺寸算出一个假视口（曾算出 500×57），据此判断布局问题会得出完全错误的结论。截图前先把 iframe 写成真实设备尺寸。
