# Android 截图方案盘点、需求分级与通用设计

**2026-12-02 · 通用方案与嵌套滚动实验。** 能力和版本依据 Android SDK、AndroidX、图形规范及 AOSP 源码。Android 11 模拟器三轮实测中，两种方案都截全了嵌套 ScrollView。离屏展开保持两个视口不动，前台拼接每轮使父子容器各移动 5 次，主线程帧回调间隔 P95 也更长。[实测结果与原图](evaluation.md) · [Demo 运行入口](../../demos/android/README.md#嵌套滚动截图)

## 一、Android 有哪些截图方案

按取图机制和调用入口列清单。基于同一机制的库与 API 重载合并列举。表中同时标出谁能取得产物，因为系统保存一张截图、测试工具导出一张图、应用收到一张 Bitmap 是三个不同的交付结果。

| 方案 | 能取得的图像 | 使用入口 |
| --- | --- | --- |
| View 绘制到 Bitmap | 已布局的 View 或子树 | 应用内 `View.draw(Canvas)`、AndroidX `drawToBitmap()`。[AndroidX View](https://developer.android.com/reference/androidx/core/view/ViewKt) |
| Compose 图层导出 | 指定节点已记录的绘制内容 | 应用内 `GraphicsLayer.toImageBitmap()`。[Compose 图形层](https://developer.android.com/develop/ui/compose/graphics/draw/modifiers#composable-to-bitmap) |
| PixelCopy | 指定 Window、Surface 或 SurfaceView 的已提交像素，可整面或按区域读取 | 持有相应源的应用。[PixelCopy](https://developer.android.com/reference/android/view/PixelCopy) |
| TextureView 纹理快照 | 一个 TextureView 的当前纹理 | 应用内 `getBitmap()`。[TextureView](https://developer.android.com/reference/android/view/TextureView#getBitmap()) |
| 自有图形引擎读回或重绘 | 渲染器自己拥有的帧缓冲、纹理或场景 | 例如 OpenGL ES 帧缓冲读回、RenderNode 离屏渲染。[OpenGL ES 读回](https://github.com/KhronosGroup/OpenGL-Refpages/blob/main/es3/glReadPixels.xml) · [HardwareBufferRenderer](https://developer.android.com/reference/android/graphics/HardwareBufferRenderer) |
| 独立布局或独立显示面出图 | 用相同数据重建的一个控件、一页或一批条目 | 应用自建布局、离屏渲染器，或仅承载自有内容的虚拟显示。[布局过程](https://developer.android.com/guide/topics/ui/how-android-draws) · [DisplayManager](https://developer.android.com/reference/android/hardware/display/DisplayManager#VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY) |
| 文档级导出后栅格化 | 文档区域或分页图像 | 自有文档渲染接口、HTML 打印输出后按 PDF 页生成位图。[HTML 打印](https://developer.android.com/training/printing/html-docs) · [PdfRenderer.Page](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer.Page) |
| 滚动取图与拼接 | 多个视口拼成的长图或分块图片 | 应用驱动真实组件或独立副本，组合使用上述取图能力 |
| MediaProjection | 用户选择共享的设备屏幕或单个应用画面 | 普通应用在系统授权会话内，经虚拟显示输出到图像接收端。[MediaProjection](https://developer.android.com/media/grow/media-projection) |
| 系统截图与系统长截图 | 系统保存的截图或用户选定的长截图范围 | 用户通过系统入口发起。滚动组件可用 `ScrollCaptureCallback` 向系统提供图块。[系统截图入口](https://support.google.com/android/answer/9075928?hl=en) · [系统长截图回调](https://developer.android.com/reference/android/view/ScrollCaptureCallback) |
| 无障碍服务截图 | 指定显示或窗口的图像，也可以仅触发系统截图动作 | 用户已启用、声明截图能力的辅助服务可用 `takeScreenshot` 或 `takeScreenshotOfWindow` 取回像素。全局截图动作的产物归系统流程。[AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) |
| 系统角色交付截图 | 助手会话的画面快照，或用户确认的笔记裁图 | 符合条件的系统助手或笔记角色，由系统交付 Bitmap 或 URI。[助手截图回调](https://developer.android.com/reference/android/service/voice/VoiceInteractionSession#onHandleScreenshot(android.graphics.Bitmap)) · [笔记裁图 Intent](https://developer.android.com/reference/android/content/Intent#ACTION_LAUNCH_CAPTURE_CONTENT_ACTIVITY_FOR_NOTE) |
| 系统合成器和显示硬件读回 | 显示或指定图层树的图像 | 系统组件或 OEM 集成可用 AOSP 显示／图层采集。部分硬件另提供显示读回能力。[AOSP ScreenCapture](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-14.0.0_r1/core/java/android/window/ScreenCapture.java) · [HWC 显示读回](https://android.googlesource.com/platform/hardware/libhardware/+/bc04a28238082241973fce57a7c3fe2cb2bccd9e/include/hardware/hwcomposer2.h) |
| 系统任务快照 | 最近任务缩略图等由系统留存的任务画面 | Window Manager 按任务生命周期采集与缓存。[AOSP 任务快照](https://source.android.com/docs/core/perf/task-snapshots) |
| 设备测试、ADB 与开发工具截图 | 设备当前显示、目标窗口、测试节点或浏览器页面图像 | Instrumentation 的 `UiAutomation`、AndroidX 测试工具、已授权调试端的 `screencap`，以及浏览器调试会话的 `Page.captureScreenshot`。[UiAutomation](https://developer.android.com/reference/android/app/UiAutomation) · [ADB 截图](https://developer.android.com/tools/adb#screencap) · [浏览器调试协议](https://chromedevtools.github.io/devtools-protocol/tot/Page/#method-captureScreenshot) |
| 主机端截图测试 | 测试渲染环境中的组件或预览图像 | 本地测试或 CI，如 Compose Preview Screenshot Testing。[Android 截图测试](https://developer.android.com/training/testing/ui-tests/screenshot) |
| 历史快照接口 | 旧版 View 绘制缓存、WebView 的 Picture 快照 | 维护存量代码时可能遇到的 `getDrawingCache()`、`capturePicture()`。[View](https://developer.android.com/reference/android/view/View#getDrawingCache()) · [WebView](https://developer.android.com/reference/android/webkit/WebView#capturePicture()) |

## 二、按需求分级，比较限制与取舍

**范围**分为屏内、部分屏外、完全屏外，以最终要求交付的区域为准。**滚动完整度**分为当前视口、指定内容区间、指定容器全文、选定的父子容器均展开。**静默要求**区分允许前台滚动、前台位置和焦点须保持、以及还须在持续交互下满足帧耗时预算。三项可以组合，例如“完全屏外 + 只要一个区间 + 前台保持稳定”。若要求启动时也无系统交互，授权条件要另行检查。

### 同一组选型问题下，各方案能做到哪一步

| 候选方案 | 屏内与屏外能力 | 滚动截全与嵌套 | 静默条件与主要取舍 |
| --- | --- | --- | --- |
| View 绘制、Compose 图层 | 能选定一个节点。已完整布局且可重绘的子树，即使被父容器裁掉也可绘制。Compose 只能导出记录到该层的内容 | 普通静态内容子树可整绘。未创建的懒列表项、独立 Surface 不会凭空出现 | 无需移动前台。View 软件绘制可能改变硬件效果，且会占用 UI 线程。适合导出控件自身内容 |
| PixelCopy、TextureView | 适合已经提交的窗口或绘制面。PixelCopy 整面 Surface 从 API 24 起，窗口与区域重载从 API 26 起。TextureView 只读取本纹理 | 单次取得源内已有像素。扩大矩形无法获得视口之外尚未画出的内容 | 一般无需改动界面。需等首帧、检查实际覆盖和复制开销。适合定位同一窗口内的显示问题。涉及独立 Surface、弹窗或其他窗口时，要检查图层来源。[PixelCopy](https://developer.android.com/reference/android/view/PixelCopy) · [SurfaceView 合成](https://source.android.com/docs/core/graphics/arch-sv-glsv) |
| 自有图形引擎 | 可读当前帧。渲染器若支持在给定坐标重绘，也可生成屏外区域 | 只有引擎拥有完整场景与坐标时才可生成全图 | 可独立于前台 View。需处理 GPU 同步、读回开销，以及图层版本是否一致。适合由应用掌控的画布、纹理或场景 |
| 独立布局或显示面 | 有数据、样式和可用渲染宿主，就能创建未上屏内容 | 适合虚拟列表、分页和嵌套展开，可固定数据版本后分块生成 | 保留前台位置。代价是额外布局、资源和内存，同进程 View 副本仍可能与前台争用主线程。需核对字号、换行和临时 UI 状态 |
| 文档导出 | 可覆盖源文档的屏外区域和全部页面 | 适合文档自有的分页或分块，原生浮层和独立控件需另外处理 | 通常无需驱动前台滚动。打印样式和分页可能改变版式，只有成品接受文档排版时才选。WebView 整页绘制另有全局配置时机和性能成本。[WebView 整页绘制](https://developer.android.com/reference/android/webkit/WebView#enableSlowWholeDocumentDraw()) |
| 滚动拼接 | 能捕获滚动后显露的部分，仅需一个屏外区域时可滚到位后只取一次 | 可覆盖真实组件，但要获得实际位移，处理末段、粘性标题、延迟加载和父子各自的滚动量 | 前台拼接会移动界面。可独立出图的副本能避免前台移动，但仍要承担渲染开销。多段画面属于不同时刻 |
| MediaProjection | 适合用户要求授权范围内的合成画面。API 21 起支持设备投影，Android 14 起可选单个应用，单应用共享排除系统 UI | 只能读共享范围中的可见像素，截全文仍需数据或滚动 | 每次新会话须用户同意，会话内可连续取帧。系统提示和安全窗口规则仍适用。适合用户主动共享或采集跨窗口画面。[MediaProjection](https://developer.android.com/media/grow/media-projection) · [安全窗口](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE) |
| 系统截图与系统长截图 | 单帧对应用户看到的受支持画面 | API 31 起，系统长截图选择一个滚动目标，由其按请求供图。系统选择范围，父子全文需组件自己定义输出 | 用户发起且可见。适合交付给用户的系统截图，应用主动取得完整 Bitmap 要另选路径。[ScrollCaptureCallback](https://developer.android.com/reference/android/view/ScrollCaptureCallback) |
| 无障碍服务、系统角色 | 有相应身份时才可取系统允许的画面。辅助服务可分别在 API 30、34 起取显示、窗口截图。助手、笔记角色按各自会话交付 | 单帧类能力，不能直接展开任意第三方滚动树 | 服务启用、截图能力声明、调用频率、角色或用户确认因入口而异。只有产品本身具备对应身份且符合该入口用途时才参与选型 |
| 系统合成器、显示硬件读回、任务快照 | 系统权限和硬件支持决定能否取显示或图层。任务快照只代表系统留存的任务状态，时效性取决于采集时机 | 都不能补出未布局的内容。安全层与设备策略也会限制输出 | 适合系统集成或最近任务展示。预装本身不足以获得静默读屏权限。[AOSP 屏幕读取限制](https://source.android.com/docs/core/permissions/restricted-screen-reading) |
| 设备测试、ADB 与开发工具 | 在已授权测试环境获取真机或模拟器画面 | 可由测试驱动滚动后拼接，仍然存在时序、遮挡和接缝问题 | 适合复现与验收。授权调试连接或 instrumentation 属于测试环境条件 |
| 主机端截图测试 | 可构造任意组件状态并渲染参考图 | 可构造不同长度、嵌套和分页样本 | 不占用用户设备，适合比较排版。真机窗口合成、设备安全层及输入流畅度需要设备验证 |
| 历史快照接口 | 能覆盖对应旧控件可提供的内容，硬件渲染兼容性有限 | 无法覆盖现代虚拟列表或通用嵌套全文 | View 绘制缓存在 API 28 废弃，WebView Picture 快照在 API 19 废弃。仅为存量兼容保留，新方案用上面的受支持路径 |

### 滚动全文的选择规则

| 内容结构 | 首选做法 | 必须明确的边界 |
| --- | --- | --- |
| ScrollView / NestedScrollView 中的静态内容 | 绘制已完整布局的内容子 View，按内容坐标取块 | 容器外固定栏是否入图，子树是否还有独立滚动区。[ScrollView](https://developer.android.com/reference/android/widget/ScrollView) |
| RecyclerView、LazyColumn / LazyRow、网格 | 用不可变数据和同宽布局逐项或分页渲染 | 已挂载的子项无法代表全集。保留跨度、装饰、展开和选中状态。分页或无限数据要约定截止项。[RecyclerView](https://developer.android.com/develop/ui/views/layout/recyclerview) · [Compose 懒列表](https://developer.android.com/develop/ui/compose/lists) |
| WebView 或自定义文档 | 需要文档版式时优先文档级分块，需要视口外观时用等宽渲染副本 | 等待字体和图片就绪。宽度、缩放或打印样式变化会导致重排 |
| 同向嵌套 | 只展开外层则保留内层当前视口。只展开内层则直接以它为目标。两层均展开则先测内层全文，再重排外层后续项 | 真实滚动时父子可能分别消费位移。各层单独记录锚点和偏移，固定栏按约定出现一次。[嵌套滚动协议](https://developer.android.com/reference/androidx/core/view/NestedScrollingParent3) |
| 异向嵌套或分页 | 按约定只取当前横页的纵向全文，或按页序分别导出全部内容 | 明确横排、换行或分页的输出顺序。ViewPager2 在保留范围外的页可能已从 View 层级移除。[ViewPager2](https://developer.android.com/reference/androidx/viewpager2/widget/ViewPager2#setOffscreenPageLimit(int)) |

**不可兼得的组合也要能得出选型结论。** 如果组件只在滚入前台后产生像素，又没有独立副本、内容数据或导出接口，那么“截全 + 前台保持不动”缺少图像来源。若要求多层保持同一显示帧，分别对两个 Surface 成功执行 PixelCopy 也不足以证明同步，需要能提供指定合成画面的来源或可验证的冻结帧。

## 三、一套通用截图方案

设计一个统一的应用侧截图入口。它接受不同需求，先建立可执行计划，再向同一个输出端交付一帧或一系列图块。专用身份的后端由对应运行环境提供。系统长截图从系统回调进入，复用内容渲染和图块生成。这样，普通应用、系统集成和设备测试都能共享坐标、覆盖校验和输出逻辑，又能保留各自的授权与交付方式。

```mermaid
flowchart LR
    A["应用截图请求"] --> B["检查范围、图层、身份与交互约束"]
    B --> C["窗口或绘制面取帧"]
    B --> D["按内容区域绘制"]
    B --> E["按实际位移滚动取图"]
    B --> F["告知缺少的授权或能力"]
    C --> G["校验图层、覆盖和版本"]
    D --> G
    E --> G
    G -->|"应用请求"| H["Bitmap、图片文件或分页"]
    S["系统长截图按区域请求"] --> B
    G -->|"系统请求"| T["会话 Surface"]
```

### 1. 请求、能力与产物

| 对象 | 必要信息 | 用途 |
| --- | --- | --- |
| 截图请求 | 目标及其坐标系、矩形或条目区间、各滚动容器的展开范围，以及遮挡、同帧或同一数据版本要求 | 定义哪部分必须入图，以及怎样才算完整 |
| 执行约束 | 调用身份和已有授权，是否允许交互授权、移动前台或部分交付，UI 线程预算、时限及输出像素预算 | 在操作界面前排除不符合条件的路径 |
| 来源能力 | 可读取的源、图层和区间，是否支持直接取帧、独立重绘或滚动，帧标识或数据版本（若可用），线程和生命周期要求 | 对同一请求比较候选方案。组件可注册文档或列表导出能力 |
| 输出约定 | 输出类型（单张 Bitmap、单个文件、分页文件、系统会话 Surface），以及尺寸、顺序和内存上限 | 决定整帧交付、流式写入或分页。明确谁持有结果 |

对外提供一个 `capture(request)` 入口，对内把取图后端约定为四个操作。这样新增自定义滚动组件时，组件只需说明它能读到什么、怎样按区域交付，路由器和编码器可继续复用。

| 后端操作 | 契约 |
| --- | --- |
| `probe(request)` | 在当前宿主中检查版本、源、权限和布局状态，返回可覆盖范围、所需前台动作及不可满足的条件。探测阶段保持页面位置 |
| `open(plan)` | 建立一次采集会话，保存必要锚点，取得可用的数据版本或帧标识。会话持有临时资源 |
| `read(region)` | 按统一内容坐标返回图块、实际覆盖矩形和结束标记。整个可见窗口也可作为单个图块。可变高度或未知总长由末块的实际范围确定 |
| `close(reason)` | 成功、取消和失败均释放资源。对移动过的前台容器，按本次会话的恢复规则处理 |

### 2. 路由与组合

| 优先判断 | 执行策略 |
| --- | --- |
| 来源受保护、身份不符或需要新的用户授权 | 对当前入口给出具体状态。仅在请求允许时进入正常授权流程，授权后重新检查源和范围。系统角色、辅助服务、系统权限及 ADB 均不作为普通 APK 的自动回退 |
| 所有目标像素已存在，要求当时的画面 | 选择覆盖全部必需图层的窗口、Surface 或已授权合成源。只需控件自身样式时可改走节点绘制。多源合成前核对坐标、变换、裁剪、层级和帧一致性 |
| 屏外区域已有完整布局或完整文档 | 按目标内容坐标绘制或调用原生导出接口。仅请求一个区间时直接取区间，不遍历整个滚动容器 |
| 需展开虚拟列表或嵌套内容 | 固定数据与显示状态，建立包含每层展开策略的布局。子容器先报告展开后的尺寸，父容器再定位后续项。按输出尺寸分块调度 |
| 仅有可滚动视口 | 优先评估独立副本。只有请求允许占用前台时，才驱动实际容器。按真实新增区间裁接，并在需要时抑制重复固定栏 |
| 仍没有能覆盖范围、时序和静默要求的来源 | 返回缺少的能力，如“不可读的独立图层”“只有前台滚动才能取得后续页”。仅在调用方预先接受时交付部分区域、分页或不同保真度的结果 |

一次请求可以组合多种能力。例如，嵌套列表展开后，其中一项可能是只有当前纹理的动态图层。若允许数据快照加静态配图，先取得该项快照并记录版本，再嵌入导出布局。若要求全图对应同一个显示帧，而目标包含从未上屏的条目，就无法给出这种帧语义，应在执行前返回范围与时序冲突。

### 3. 采集、校验和交付

1. **规划。** 在目标所属线程读取必要状态，完成身份、版本、源边界、授权和内存预检。把窗口坐标、View 局部坐标、内容坐标及输出像素的变换写入计划。仅比较 Bitmap 宽高无法发现 PixelCopy 将裁剪后的源缩放到输出尺寸的问题。[PixelCopy](https://developer.android.com/reference/android/view/PixelCopy)
2. **取帧或分块。** 直接取帧应等待源完成首次绘制。图块后端接收请求内容区间，返回实际覆盖区间、像素及可用的帧标识或数据版本。只有确认到达内容末端才将空区间记为完成。如果视口连续没有新覆盖、资源等待超时或到达请求上限，则结束并注明原因。主线程仅承担必须访问 View 的操作。有界队列把已完成的像素交给工作线程拼接、编码和写盘。发起、像素就绪、最终写出三个时点分别计时。[Android 线程模型](https://developer.android.com/topic/performance/threads)
3. **校验与回退。** 对照目标范围检查覆盖、图层、顺序和重复区间。内容版本变化或源销毁时，停止混用图块。只允许在原授权、范围和交互约束下重试或换后端。控制前台滚动的操作按容器互斥，结束时恢复父子锚点。用户主动接管滚动时放弃恢复旧位置。
4. **输出。** 先写临时产物，所需图块齐全后再发布。区分完整、已获准的部分结果、需要用户授权、不支持、失败和取消。结果带实际范围、缺失位置及原因。1080 × 30000 px 的 ARGB_8888 单张像素缓冲约 **124 MiB**。单张 Bitmap 超过预算时需报告输出限制。调用方接受文件或分页时，可用支持分段写入的编码器或按页写出。[Bitmap 像素格式](https://developer.android.com/reference/android/graphics/Bitmap.Config#ARGB_8888)

### 4. 验收整套设计

| 输入与约束 | 应走的路径与通过条件 |
| --- | --- |
| 屏内裁剪区含普通 View、半透明遮挡和带帧号的独立 Surface | 检查整个区域和图层。窗口源缺层时，选择满足授权与时序的合成来源，或明确报告缺层。受保护和未授权的源能返回可区分的状态 |
| 变高虚拟列表中一个未实例化区间，要求静默 | 独立渲染指定区间。编号、原宽换行与资源就绪状态正确，前台在整个过程中保持原位置和焦点 |
| 外层列表内含只显示两行的七行内层列表，随后有页尾 | 仅外层展开时留两行。仅内层展开时只输出七行。父子均展开时七行依次出现，页尾移动到第七行后。异向分页另验页序 |
| 仅可滚动的组件，从中段开始截全 | 允许前台滚动时验证首尾、实际位移、吸顶栏和末段接缝。禁止前台滚动且无替代源时，在移动页面前返回不支持 |
| 截图时输入、窗口销毁、授权终止、取消或长图超预算 | 对照无截图时的输入结果、滚动轨迹、帧耗时 P95/P99 和峰值内存。中断后释放资源，完整结果中不能混入缺块、跨版本或未完成产物。[FrameTimingMetric](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics#frametimingmetric) |
