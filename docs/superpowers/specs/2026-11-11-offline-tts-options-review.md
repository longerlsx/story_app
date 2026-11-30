# 离线 TTS 模型与 Android 播放框架复核

日期：2026-11-11。性质：第 1–5 节针对用户提供的两轮 Gemini Argon 建议进行资料、源码和项目历史核查，不是已批准的替换方案。第一轮为 sherpa／Kokoro／Melo／Matcha，以及 tts-server-android／Legado；第二轮补核 ZipVoice／CloneTTS、fanchen／角色模型和 OmniVoice，见第 5 节。该资料核查阶段未下载权重或运行试听；随后用户授权的固定音色实际比较见第 6 节。云端不纳入实施选择，未修改产品音色、操作设备或打包 APK。

项目基线为 `a5e8047` 加工作区已有改动；当前实际后端、交付身份和用户否定 SSB1448 相似度的反馈由 [current-state.md](../../current-state.md) 维护。继续沿用免费、离线、中文男声、长听舒适及尽量一体打包的偏好。历史排除不覆盖用户这次重新研究的要求。

## 结论

第一部分没有全部试过：**sherpa 已在使用，Kokoro v1.1 曾实装；Melo 和 Matcha 尚未在本 App 实装验证。** Matcha Baker 可以作为离线速度与听感对照，但现成权重是单一女声；另有官方收录的 Matcha 中英单音色模型，性别未明确，值得先独立试听，不能因 Baker 就排除整个架构。Kokoro 的其他男声仍有试听空间，不能把“用过这个模型”写成“其所有音色都已核听”。

第二部分值得借鉴具体实现，不能从“成熟框架”推导出更像的声音、未知字符永不停读或小米后台问题已解决。Story App 已有多数被列举的播放能力；本轮发现的实际差异集中在**更早交付可播放音频**和**按阶段记录错误**。这些是可进一步验证的建议，未成为实施待办。

## 1. 模型事实与我们的尝试范围

| 对象 | 官方事实 | 项目已有证据与选择影响 |
| --- | --- | --- |
| sherpa-onnx | 是支持多种模型的运行时；官方提供 Android Demo 和 `TextToSpeechService` | 当前已用 1.13.8。改成系统插件仍调用本地合成引擎，不会凭封装改变音色或计算量。[官方服务源码](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/android/SherpaOnnxTtsEngine/app/src/main/java/com/k2fsa/sherpa/onnx/tts/engine/TtsService.kt) |
| Kokoro v1.1-zh | 103 声：55 中文女声、45 中文男声、3 英语女声；中文男声 SID 58–102；有 FP32 和 INT8 包 | 我们早期用的就是 v1.1，曾开放男声 58／59；不等于已试听全部 45 男声。可继续筛声音，但不预设接近参考视频。[音色表](https://k2-fsa.github.io/sherpa/onnx/tts/all/Chinese-English/kokoro-multi-lang-v1_1.html)、[下载说明](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/kokoro.html) |
| Melo `vits-melo-tts-zh_en` | 现成转换版只有 1 声，44.1kHz；FP32 170MB、INT8 53.5MB。所核原模型配置只标 `ZH`，未查到明确性别说明 | 之前调查并保存过公开样音，未在本 App 实装。官方明确英文词须在词典内才可发音，不能承诺任何英文都不吞字。[官方边界](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/vits.html#vits-melo-tts-zh-en-chinese-english-1-speaker)、[权重目录](https://huggingface.co/csukuangfj/vits-melo-tts-zh_en/tree/main)、[原配置](https://huggingface.co/myshell-ai/MeloTTS-Chinese/raw/main/config.json) |
| Matcha `matcha-icefall-zh-baker` | 单一中文女声，22.05kHz；现成声学模型固定 3 步，75.6MB；另需声码器，官方示例 Vocos 约 51MiB。所查目录未提供 INT8 | 只做过资料调查，未在本 App 实装。适合保留为性能／听感对照，不能作为男声成品交付。[官方说明](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/matcha.html)、[权重目录](https://huggingface.co/csukuangfj/matcha-icefall-zh-baker/tree/main) |
| Matcha `matcha-icefall-zh-en` | 官方收录作者 dengcunqin 的中英模型；1 声、16kHz、3 步声学模型加独立 Vocos；有 Android APK 和 Kotlin 示例，模型卡未明确性别 | 本轮新增线索，值得先独立试听，尚不能当成已确认的男声。没有验证本项目固定运行时、16kHz 播放及新前端的适配，不能只替换文件就宣称接入完成。[官方样音／接入页](https://k2-fsa.github.io/sherpa/onnx/tts/all/Chinese-English/matcha-icefall-zh-en.html)、[模型卡](https://huggingface.co/csukuangfj/matcha-icefall-zh-en) |

**Matcha 架构不等于 Baker 这一个声音。** 换成中文男声需要相应训练权重，调整 SID 或音调不能把单女声权重变成另一个已训练男声。sherpa 还明确区分其支持的 icefall 导出模型与原始 Matcha-TTS 项目的模型，不能随便下载一个同名 checkpoint 就视为可直接加载。[模型兼容说明](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/matcha.html)

Matcha Baker 有官方 [独立样音与 Android 安装包入口](https://k2-fsa.github.io/sherpa/onnx/tts/all/Chinese/matcha-icefall-zh-baker.html)。低成本下一步是把 Baker 与中英版分开试听，再决定哪些值得投入性能实验；这不表示用户已经同意改用女声。本轮有限补查未找到有明确男声标注、可下载且能由 sherpa 直接加载的额外中文 Matcha 成品，不将“未找到”写成“不存在”。Baker 训练数据另有官方非商业限制说明，免费使用与无限制分发不能混为一谈；本轮个人研究不因此增加审批步骤。[官方数据说明](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/matcha.html#matcha-icefall-zh-baker-chinese-1-female-speaker)

**速度和发热的证据必须分开。** sherpa 的公开 RTF 表来自 Raspberry Pi 4，而非 Android 手机：四线程 Matcha Baker 为 0.391、Melo 为 2.518、Kokoro v1.1 为 3.191。这给 Matcha 的速度研究提供线索，但没有测量手机功耗，也不能与当前 Piper 在其他设备／模型配置下的数据直接比。未核到支持 Gemini“主流 Android Kokoro RTF 0.15–0.3，极省电”的充分一手证据。[官方 RTF 表](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/rtf.html)

项目自己的 Kokoro v1.1 曾由 INT8 改为更快的 FP32。15 Ultra 的一次 USB 供电、前台短窗实测逐句 RTF 中位数约 0.643，单次 PSS 约 725MiB；不是热态长听或电耗结论。这是重新评估的基线，不是禁止研究其余声音的理由。[当时实施与测量记录](../plans/2026-09-20-offline-listening.md)

## 2. sherpa 文本前端不能包办小说朗读

“内置 cppjieba，因此 App 不需要处理数字、符号、多音字”的概括不成立。sherpa 按模型选择不同前端，数字规范化 FST 也需要显式配置；当前 Piper 路径使用静态 `CharacterLexicon` 和词条匹配，`use_g2pw` 不等于手机运行神经 G2PW。词典补充可以改善命中词的读音，却不会自动完成上下文理解、原文定位和自然停顿。[前端选择及 FST 配置](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/sherpa-onnx/csrc/offline-tts-vits-impl.h)、[词典处理](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/sherpa-onnx/csrc/character-lexicon.cc)、[匹配实现](https://github.com/k2-fsa/sherpa-onnx/blob/v1.13.8/sherpa-onnx/csrc/phrase-matcher.cc)

因此当前 App 的语境化数字处理、未知符号局部降级、空段继续、中文自然边界和原文偏移映射仍有必要。将来换模型时应保留这些职责，再按新模型能力调整，不能把现有前端全部原样套入或全部删除。

## 3. Android 框架的真实能力

### tts-server-android

源码核对固定在 `compose` 分支提交 `49b4a7c33496110b62a5e727b76458bdec0aa6e7`，提交日期 2025-07-14。它主要是系统 TTS 聚合与路由服务，向 Android 返回音频；小说章节、页面和阅读进度属于调用它的阅读器。

| Gemini 的概括 | 直接源码显示的范围 |
| --- | --- |
| 成熟多角色识别，覆盖各种引号 | 默认 JS 按 `“` 和 `”` 分出旁白／对话两个标签，没有 `「」` 分支或人物身份理解；可自定义规则扩展。[默认规则](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/app/src/main/assets/defaultData/speech_rule.js) |
| 原生本地 ONNX 推理 | 所核工厂提供已安装的 Android TTS 引擎和插件两条路径，未发现内置 ONNX 提供器；转接另装 Sherpa 引擎与直接加载我们的模型是不同实现。[工厂](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/lib-tts/src/main/java/com/github/jing332/tts/SpeechServiceFactory.kt)、[Android 引擎转接](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/lib-tts/src/main/java/com/github/jing332/tts/speech/local/AndroidTtsEngine.kt) |
| 直接得到阅读器的 AudioTrack 和完整后台能力 | 它实现 `TextToSpeechService`，经 `SynthesisCallback.audioAvailable()` 交出 PCM；有前台通知和可选锁，但不是我们拥有章节、媒体控制和进度的阅读服务。[系统服务](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/app/src/main/java/com/github/jing332/tts_server_android/service/systts/SystemTtsService.kt) |
| 预取两句保证零间隔 | 实际有容量 256 的事件／音频块 Channel、串行音源请求及取消，不能把块数当两句，也不能从源码保证任何手机零间隔。[合成调度](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/lib-tts/src/main/java/com/github/jing332/tts/synthesizer/AbstractMixSynthesizer.kt) |
| 能统一解决符号和分句 | 默认按若干句末标点分句，并过滤纯空白／控制符／标点／符号段；这不覆盖夹在中文里的未知字符，更不能替代模型词典与数字读法。[文本工具](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/lib-common/src/main/java/com/github/jing332/common/utils/StringUtils.kt) |

### Legado

截至本轮核查，[官方 `gedoor/legado`](https://github.com/gedoor/legado) 的 `main` 只有 README 和公告图片、一次提交，README 明确说明删除项目内容。现在不能按 Gemini 给出的官方地址直接抽取 `ReadAloudService`／`TTSReadAloudService`。这只说明当前官方入口缺失，不代表所有历史副本都不存在；本轮没有把未核实镜像当成官方最新版。

## 4. 对本项目真正值得借鉴的两点

现有 [ReaderTtsService](../../../app/src/main/java/com/longerlsx/storyapp/feature/reader/tts/ReaderTtsService.kt) 已有前台媒体服务、MediaSession、焦点处理、耳机断开暂停、定时及跨章；[ReaderTtsAudioPreparation](../../../app/src/main/java/com/longerlsx/storyapp/feature/reader/tts/ReaderTtsAudioPreparation.kt) 已有两槽预合成和取消。没有证据支持为了同名能力整体迁移为系统插件。

1. **让可播放音频更早交付。** tts-server 在音源支持流式时逐块处理 PCM 并交给消费端；我们当前 [OfflineReaderTtsEngine](../../../app/src/main/java/com/longerlsx/storyapp/feature/reader/tts/OfflineReaderTtsEngine.kt) 先完成段内全部语义单元、调整各自首尾停顿，再拼成整段播放，native callback 仅用于取消。值得先验证现有模型何时能交出第一块可用音频、段内单元提前播放能否缩短等待，再决定改动。必须保留边界停顿、有限缓存、取消与焦点控制、真正播完才确认进度。不能盲搬 256 块容量或全局静音跳过。[对照实现](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/lib-tts/src/main/java/com/github/jing332/tts/DefaultResultProcessor.kt)
2. **按阶段记录可关联的错误。** 对照项目区分文本处理、音源请求、音频源和解码错误；我们已有过程 Logcat，但没有 App 自己持久化、可导出的崩溃记录。这一方向更贴合“客户手机难拿到”的实际问题。阶段日志与系统退出原因、原生崩溃取证仍要分别设计，本轮未验证 tts-server 自带可直接复用的持久化原生崩溃报告。网络重试／备用音源也不能直接用于本地确定性错误。[事件入口](https://github.com/jing332/tts-server-android/blob/49b4a7c33496110b62a5e727b76458bdec0aa6e7/app/src/main/java/com/github/jing332/tts_server_android/service/systts/SystemTtsService.kt)

预取解决等待，不减少每段模型计算。按当前“自然速度合成后快放”的方式，1.45× 持续播放需要平均 RTF 低于约 `1/1.45≈0.69`，还要留负载余量；多缓存两段无法弥补长期算力不足。因此以上机制不等于已找到更低发热或更像参考的声音。

本轮由三个子代理分别核查模型、sherpa 前端和 Android 框架，主代理复核关键官方资料、默认规则与当前调用链后汇总。无产品行为变更，未运行产品测试；后续声音仍应分文件、清楚标名并由用户试听确认，机器相似度只作筛选依据。

## 5. Argon 第二轮推荐：ZipVoice、固定角色模型与 OmniVoice

### 与当前项目的关系

当前 App 用 Piper AISHELL-3／SSB1448，不是 Kokoro。因此“直接替换当前 Kokoro 文件”不符合实际调用链。用户要求研究这份建议，不代表已经批准重新启用旧模型、改成多角色或安装外部引擎。

ZipVoice-Distill 就是此前雷军音色使用的模型。我们已试过 INT8、线程调整、4／3／2 步、完整与 1.930 秒参考；两步出现清晰度投诉，短参考试用后来因频繁失真被撤回。三步完整参考曾有一轮真机温升改善，但没有完成长期低热目标。上述经验只约束那些已测配置，不证明所有参考或新的硬件实现均不可行。[历史证据及限制](../../knowledge/2026-09-23-offline-tts-thermal-handoff.md)

`fanchen-wnj` 以前已提供过真实小说同文试听，后来选择了 ZipVoice；没有记录用户对它作“油腻、咯痰”评价。该评价明确针对 Piper 超文，超文不是本轮新发现。[wnj 历史试听](2026-09-21-chinese-tts-quality-research.md#真实小说同文试听)、[超文反馈](2026-10-21-offline-tts-landscape.md#12-超文原速喉音反馈与后续筛选)

### CloneTTS：新变量是硬件加速，而非再次减少步数

ZipVoice 的约 123M 参数、Zipformer 流匹配与 Emilia 10 万小时训练有论文依据；零样本克隆确实无需为每个新声音训练。它们不能推出任何两秒切片都有可靠音质，或所有旗舰手机均可低热倍速播放。上游说明建议短参考以加速，但给出的 Distill 最低步数为 4，并明确 INT8 存在音质取舍。[论文](https://arxiv.org/html/2506.13053v3)、[上游使用说明](https://github.com/k2-fsa/ZipVoice#3-guidance-for-better-usage)

CloneTTS 当前公开仓库固定提交 `e2095e9b198c0e9f46a20d8f22ffc1c727e24e45` 仅含 README 和两篇指南，没有 Android／C++ 实现、QNN 调用或构建工程。最新 v0.7.1 提供约 299.5MB APK；自动生成的源码压缩包仍只是文档仓库。不能称为可直接抽取源码的开源 Android 实现。[仓库](https://github.com/sipeter/CloneTTS/tree/e2095e9b198c0e9f46a20d8f22ffc1c727e24e45)、[发布包](https://github.com/sipeter/CloneTTS/releases/tag/v0.7.1)

v0.7.0 发布说明明确：**极速蒸馏模型停止新下载，由 NPU 模式替代。** 作者称部分骁龙旗舰可使用 QNN／HTP，另需约 600–740MB 的芯片专用包，冷准备约 10 秒，超过固定长度时回退 CPU。约两倍速度、较低温升都是作者声明，尚无本项目实测或公开可复跑的完整温耗证据；也不能扩展为天玑 NPU 已支持。[发布说明](https://github.com/sipeter/CloneTTS/releases/tag/v0.7.0)、[固定版指南](https://github.com/sipeter/CloneTTS/blob/e2095e9b198c0e9f46a20d8f22ffc1c727e24e45/docs/CloneTTS%20Beginner%27s%20Guide%20%26%20FAQ.md)

因此它值得在取得合适手机时作外部对照：用固定参考和相同小说正文，确认实际 NPU 生效后比较 CPU／NPU 的声音、首句等待、持续播放和温升。声音别名及 HTTP 多角色路由属于作者提供的产品能力说明，不等于模型更省算力。若对照成立，仍须解决源码／SDK可得性或外部引擎依赖，不能直接等同于已经能够一体打包。

### fanchen 与 804 编号：数量不是声音身份

| 推荐项 | 核到的事实 | 对选择的影响 |
| --- | --- | --- |
| `fanchen-wnj` | 官方确认为单男声、16kHz；数据集标 N/A，未找到“商业级有声书训练语料／最佳叙事质感”的来源 | 可以保留历史对照，不能包装成未试的新声音。[官方说明](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/vits.html#csukuangfj-vits-zh-hf-fanchen-wnj-chinese-1-male) |
| `fanchen-C` | 187 个说话人属实，但配置仅列数字 0–186，没有姓名／性别表；原前端为 `chinese_cleaners` | 未确认“大量男声”，也没有依据称其为 BERT 增强版。可筛选具体声音，不预设整体音质。[原配置](https://huggingface.co/csukuangfj/vits-zh-hf-fanchen-C/blob/main/G_C.json) |
| `theresa`／`eula`／`zenyatta` | 原发布方分别加载同名权重，再选指定 SID：德丽莎 193、优菈 124、禅雅塔 93；禅雅塔来自《守望先锋》 | `n_speakers=804` 不能直接解释成每份权重均含 804 个完整、已命名角色。没有核得所声称的钟离等角色映射。[映射](https://huggingface.co/spaces/zomehwh/vits-models-genshin-bh3/blob/main/pretrained_models/info.json)、[实际加载代码](https://huggingface.co/spaces/zomehwh/vits-models-genshin-bh3/blob/main/app.py) |
| `chaowen-medium` 超文 | 单声，22.05kHz，众包数据，由小雅微调；未核到“百元手机满速且不热”实测 | 已有用户否定反馈，暂不重推；不把原先听感问题推断成特定声学原因。[原模型卡](https://github.com/rhasspy/piper-samples/blob/master/samples/zh/zh_CN/chaowen/medium/MODEL_CARD) |

具体反例：原发布方的 Bronya 与 Theresa 都用 SID193，但分别加载 `bronya.pth` 与 `theresa.pth`，所以角色身份必须包含权重，不能只看编号。此证据也不证明其余 SID 全无效。Zenyatta／SID93 是有明确映射的新试听线索；是否适合小说旁白、是否像原视频仍未知，不因角色声优身份提前宣称优质。

官方 Pi4 四线程 RTF 为 fanchen-C 1.600、wnj 1.608、theresa 2.210、eula 2.231。它们不是手机温耗，但足以否定“所有 VITS 都极低计算、完全不发热”的笼统保证。不同模型不能只按 VITS 标签归为当前轻量 Piper 的性能水平。[官方测试表](https://k2-fsa.github.io/sherpa/onnx/tts/pretrained_models/rtf.html)

### OmniVoice：能力是真实新增，手机成本尚未解决

`k2-fsa/OmniVoice` 确为 0.6B 扩散语言模型，支持参考声音克隆、无参考声音设计、笑声／叹气等标签。官方说明克隆是主要训练任务、表现更稳定；对“接近原视频”的目标，参考录音克隆比仅描述一种男声更直接。[官方模型卡](https://huggingface.co/k2-fsa/OmniVoice)、[使用说明](https://github.com/k2-fsa/OmniVoice)

不过 `instruct` 是受限属性组合：`male`、`low pitch` 有效，`magnetic`、`calm` 不在支持表，当前 `_resolve_instruct` 会对未知项抛出 `ValueError`。因此推荐中的具体字符串不能原样当作可执行示例。[属性表](https://github.com/k2-fsa/OmniVoice/blob/master/docs/voice-design.md)、[校验源码](https://github.com/k2-fsa/OmniVoice/blob/master/omnivoice/models/omnivoice.py)

社区 ONNX 包确实存在，资源成本需要把主干、参考编码器和声码器一起计算：gaber 发布包分别为 993MB、654MB、86MB，另有配置约 12MB，合计约 1.75GB，且并非全部 INT8。另一导出实现将 FP16 只用于存储、计算仍用 FP32，作者测试中 INT8 反而更慢。文件大小不等于峰值内存，更不能从整机 8GB 推出后台长期倍速可用。[gaber 发布包](https://huggingface.co/gaber/OmniVoice-ONNX-CPU-INT8)、[另一作者的实现边界](https://huggingface.co/KitsuMate/omnivoice-onnx)

官方速度证据来自 GPU，社区另有桌面 CPU 或单步主干测量，不能换算成小米的完整合成速度。所查 sherpa 模型配置与官方 Android APK 清单尚无 OmniVoice，支持请求也未构成已合入证明；社区导出仍可能依赖 Python 采样循环。Android 要配套前端、迭代生成、编解码与取消处理，不能只换一个模型文件。[sherpa 配置](https://github.com/k2-fsa/sherpa-onnx/blob/master/sherpa-onnx/csrc/offline-tts-model-config.h)、[支持讨论](https://github.com/k2-fsa/sherpa-onnx/issues/3486)、[Android 清单](https://k2-fsa.github.io/sherpa/onnx/tts/apk-engine.html)

### 本轮建议与停止线

优先继续低成本、分文件的声音筛选：Matcha 中英版和有确切权重／SID的新声音仍可作为候选；不因“804”就批量生成，也不把未标性别的 Melo 排除为已确认女声。CloneTTS 的 NPU 路线留作取得手机后的针对性对照。OmniVoice 可以先评价电脑上的克隆听感；若仍不符合目标，就没有理由先投入 Android 移植，听感通过也不等于手机低热已通过。这些是建议顺序，本轮没有运行试听或实施。

Kokoro 的“塑料感、鼻音重”可以是个人听感描述，但不能从架构推出所有中文男声都如此。v1.1-zh 的模型卡明确为本轮训练增加专业中文 100 人数据，仅另混入三小时英文数据；用“训练重心在英文”概括该具体版本不准确。固定音色模型仍可成为长听选择，不必因架构年代先淘汰。[Kokoro v1.1-zh 模型卡](https://huggingface.co/hexgrad/Kokoro-82M-v1.1-zh)

本节由三名子代理分别核对 CloneTTS、固定音色与 OmniVoice，主代理复核关键来源和历史记录后汇总。新增许可事实只记录于选择边界：ZipVoice Emilia 预训练权重和 OmniVoice 官方权重标 CC-BY-NC，不能用运行时代码的 Apache-2.0 覆盖它们；这不为当前个人研究增加审批流程。[ZipVoice 权重说明](https://huggingface.co/k2-fsa/ZipVoice#4-license)、[OmniVoice 权重说明](https://huggingface.co/k2-fsa/OmniVoice#license)

## 6. 固定音色实际比较（2026-11-11）

用户随后要求将这一批声音与最初视频实际比较。本阶段独立下载 sherpa 官方发布的 fanchen-C、theresa、eula、zenyatta 和超文模型，复用已有 wnj 与 Piper SSB1448；未替换产品资源。来源为 [sherpa 官方 TTS 发布页](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models)，权重摘要和使用参数保存在[交付记录](../../../app/build/outputs/voice-match-fixed-20261111/README.md)及其 comparison.json，不重复维护在本文。

先用已有同声／异声样音复核 CAMPPlus 方法，再合成 fanchen-C 全部 187 个 SID 和五个指定模型，另加 SSB1448 旧对照。参考保留收到时的速度；候选原速和保音高 1.5× 分别排名。C 的两个速度前三名并集为 SID175／176／181／183，补第二段正文复核；其他指定模型无论分数高低都保留两段独立样音。共 192 个候选声音、一个旧对照、203 条原始录音，不是人耳逐条试听，也没有扫描三个角色模型的全部 804 槽位。

C175 原速、C181 倍速、zenyatta 的前列机器结果在第二段正文中仍有支持，可优先交给用户试听；wnj 的倍速分数受正文影响较明显。上述判断只用于安排试听顺序，不能宣称自然、像参考、优于旧声音或适合长听。两段正文取自视频画面，不是音轨逐字对齐；录屏渠道、速度和合成风格仍会影响评分。SSB1448 是用户已否定的对照，超过它不构成听感通过线。

所有声音分别导出，每声／正文／速度对应单独文件；交付保留全量 C 初筛文件及分数。407 条导出（包括参考）通过身份、完整解码、有限／非静音检查，未作主观音质验收或手机性能测试。临时脚本与中间 WAV、声纹模型交付前清理，只有可复用声音权重和用户可听产物保留。当前引擎与 APK 不变，是否选择其中一种仍以用户听感为准。

## 7. Bert-VITS2-MNN实际试听（2026-11-12）

用户同意先试Voine/Bert-VITS2-MNN，随后明确高精度不是必须。独立实验复用作者v2.0.0的Android中文前端、蒸馏BERT和MNN运行库，严格匹配两套社区2.3模型后生成AI丁真／SID0、AI科比／SID0的短文及分段小说正文，共八个独立原速／1.5×文件。实际来源、精度存储、输出身份和机器分数由[本轮交付记录](../../../app/build/outputs/bert-vits2-mnn-20261112/README.md)维护。

结果不支持直接替换产品：本次声音未显示相似度优势；188字整段在丁真模型上因系统LOW_MEMORY退出，分段成功只证明该样本能输出；作者精度执行器作用域未覆盖后续推理，不能以源码BF16／High和四线程配置宣称实际生效。基础权重缺少说话人向量、另一多角色模型为不兼容2.4，均未用改版本号或虚构SID凑数。未验证手机低热、持续倍速或主观音质；当前试验到独立样音及可行性结论停止，Story App引擎与APK未改。

## 8. 低成本试听来源检索（2026-11-12）

用户认可先验证能够运行，当前要求转为寻找低成本试听来源，允许借助已打开的Gemini交叉检索；不要求高精度。本轮仅检索公开材料，未下载大权重、生成样音、上传用户参考或小说，也未改产品。选择依据是可核实的声音用途、权重与推理入口，不以兼容Voine 2.3作为试听前提。

最值得先试的是同一公开Space保存的三套早期Bert-VITS2单声模型：

| 声音入口 | 已核实的实际调用 | 优先级 |
| --- | --- | --- |
| 散文男声朗读`kh` | [历史app](https://huggingface.co/spaces/poi1258/A-Bite-of-China-Bert-VITS2/blob/4cecaf4329f48598e013a2de85fee0a80391f900/app.py)标题为“男声朗读”，称素材来自散文朗读比赛，加载`logs/kh/kh.pth`；入口名Kanghui不构成真人身份认证 | 优先短句试音 |
| 《舌尖上的中国》旁白`boc` | [app](https://huggingface.co/spaces/poi1258/A-Bite-of-China-Bert-VITS2/blob/c0428126670e7dce7fb29f05d64df31509073c0d/app.py)标题对应舌尖，加载`logs/boc/boc.pth` | 与kh先比较 |
| IGN中国解说`ign` | [历史app](https://huggingface.co/spaces/poi1258/A-Bite-of-China-Bert-VITS2/blob/f59b38e40534e638fcad459d8971d9e959c712cd/app.py)标题为IGN中国，加载`logs/ign/ign.pth` | 共用环境跑通后可补 |

[三个现存权重](https://huggingface.co/spaces/poi1258/A-Bite-of-China-Bert-VITS2/tree/main/logs)各约630MB，可共用[中文BERT](https://huggingface.co/spaces/poi1258/A-Bite-of-China-Bert-VITS2/tree/main/bert/chinese-roberta-wwm-ext-large)的1,306,484,351字节PyTorch权重；第一声必要权重约1.94GB，三声合计约3.20GB，另加小配置及软件依赖，不需整仓下载。原代码有CPU回退；建议先按原版电脑Python生成同文独立样音，省去安卓转换。尚未验证旧依赖、严格加载、耗时或声音质量，不能称一键可运行。配置没有明确版本字段，当前SID0标签复用`ign`，后续必须以实际加载的权重标识声音，不能把三声当作同一音色或直接塞入Voine 2.3。

在线入口不等于可试听：本轮A-Bite Space状态为`RUNTIME_ERROR`、存储超过50GB；原Kanghui／Ign链接无法公开读取，没有核得可直接播放的现成样音。因此“低成本”指可望共用原推理环境，并非零下载或已经试听成功。

后备是[Stardust MiHoYo-20240527](https://huggingface.co/Stardust-minus/Bert-VITS2-models/tree/main/MiHoYo-20240527)：274MB、配置2.4，钟离7／那维莱特9／艾尔海森10／景元226有明确映射，但即用推理路径与公开样音未核通；“旁白106”不能据名确定性别。Gemini补充的[guetLzy](https://huggingface.co/guetLzy/Bert-vits2/tree/main)确有约702MB的`G_114000.pth`，配置16个命名角色，包括钟离0、神里绫人7，但无版本字段或演示，暂不排在前三声之前。

Gemini结果只作为线索：MiHoYo两版20240527／20240711均为2.4；[vic-yes](https://huggingface.co/vic-yes/Bert-VITS2-v2.0.2-ZH-JP-EN/tree/main)实际只有约703MB的`G_0.pth`等基础命名文件，不能据配置认定已有可用角色音色；[MNN issue 4241](https://github.com/alibaba/MNN/issues/4241)描述的是运行时回归及修复，不能解释为权重损坏。下一步建议仅试kh、boc各一个短句，严格加载成功后再生成独立的同文原速／倍速样音；如旧环境适配代价高则回报具体障碍，不直接扩成安卓移植。

## 9. guetLzy实际短文出音（2026-11-12）

用户随后指定先试`guetLzy/Bert-vits2`能否跑通，实际工作以此覆盖第8节的建议顺序。已完成本机CPU完整中文推理，生成钟离SID0、神里绫人SID7各约11.83秒的同文音频，并分别提供原速／保音高1.5倍MP3。四条文件完整解码、有限、非静音、峰值未越界，身份和输入一致；详细参数、来源、独立文件及证据由[本轮交付记录](../../../app/build/outputs/guetlzy-bv2-20261112/README.md)维护。

权重实际是1.1家族结构，有日文768维特征通道；“纯中文轻量版”不是已核事实。配置缺少flow层数，按checkpoint实际四层恢复官方公开构造参数`n_layers_trans_flow=4`后，官方1.1.1完整`strict=True`加载1123个参数成功，未丢键或改权重；原作者准确训练代码版本仍未知。中文前端直接复用该版G2P、音素表、word2ph与中文BERT，日文输入按原版中文路径补零，不下载日文模型。独立子代理核对版本结构与实际推理脚本，没有发现假加载或角色映射错误。

本轮只验证电脑端两条短文能实际出音，未证明逐字准确、参考音色相似、所有16个配置角色有效、手机实时率／温耗或长听稳定；未做Android转换、产品集成或APK。声音权重、配置及中文BERT约2.01GB保留用于后续试听，临时脚本、环境、下载分片和第三方源码已清理。一次性验收代码预计250行、硬上限800行，实际手写脚本157行，连同临时下载／拼接／检查命令、摘要与子代理表达式等保守计不到300行。

## 10. guetLzy系列比较与Top3（2026-11-13）

用户反馈系列听感还行，要求比较并选Top3；保留“接近最初视频的中文男旁白”目标，不把系列听感反馈写成已认可某一声的相似度。原权重与中文BERT复用，配置16个角色全部生成或复用同文A，五个男角色标签均生成B，共21条原始录音（19条新生成、两条SHA确认复用），原速／1.5倍分别得到42个比较条件与独立MP3。

独立审查后，在看到分数前固定：五个男角色候选按A／B×两种速度四项与完整参考余弦值的最低值降序选择，精确同分按SID升序。结果为**神里绫人7、钟离0、提纳里13**；两段原速均以神里绫人领先，两段倍速均以钟离领先。单看倍速的第三名是魈2，因原速尤其正文B明显下降，未进入这次跨速度名单。完整四列、单速度排名、16声A结果与独立试听由[本轮交付记录](../../../app/build/outputs/guetlzy-top3-20261113/README.md)维护，不以一个合成条件的最高分替代稳定性。

评分沿用SHA一致的CAMPPlus／sherpa-onnx1.13.8，直接解码原MP4，参考不变速；原始候选按条件先atempo再16k单声道，不先调响度。旧C／F及参考两半校准较既有记录最大误差0.000131，方法恢复通过。机器分数不是听感、相似百分比或正确朗读验收；角色标签也不证明实际声线性别或训练质量。四十二条最终MP3完整解码、非静音、峰值和时长检查通过，Top3包12条文件与全量包42条文件均独立命名并核验ZIP完整性。

仍是本机试听比较，未改产品、APK或验证Android温耗／长听。为减少反复准备，保留`.local-tts/tools`中的隔离Python环境、依赖缓存、官方源码压缩包及评分模型；本次临时脚本和解压源码已清理。一次性代码预计300行、硬上限800行；三脚本203行，连同打包、直接检查及子代理表达式保守计不到350行，未转为产品工具。

同日按用户要求补充神里绫人与现行Piper的简单本地资源比：相同CPU两线程、同文同五句，完整前端及声学合成，三次热态中位数显示CPU时间3.27倍、等待4.15倍、合成后RSS8.52倍、含加载历史峰值RSS8.99倍。当前PyTorch与sherpa／ONNX运行时不同，不能当作纯架构或安卓耗电固定倍率；方法、首次加载、原始音频长度归一化及限制见[本地成本记录](../../../app/build/outputs/tts-cost-ayato-20261113/README.md)。


## 11. 神里绫人MNN转换后的桌面成本（2026-11-13）

用户要求先转MNN，再在桌面按原条件比较，直接复用SSB1448基线并保留原速／倍速试听。本轮保持原BERT与FP32，实际完成旧1.1结构的四模块MNN转换、动态长度数值检查及同文完整合成；结果为合成后内存下降、桌面CPU与等待增加，加载峰值仍较高。数值、模型接口、独立音频和证据由[本轮交付记录](../../../app/build/outputs/ayato-mnn-cost-20261113/README.md)维护，当前结论见概览。转换的BERT图裁剪了未使用的末两层和MLM头，不能把全部收益归于运行库；显式共享RuntimeManager保证CPU两线程与High精度生效。未做蒸馏／量化、Android实测或产品接入，不能据桌面结果宣称手机提速或省电。


## 12. ZipVoice四步完整参考同文本地复测（2026-11-13）

按用户指定复测旧ZipVoice-Distill INT8四步与完整6.057秒参考，统一与本轮基线相同的两线程、57字五个外部调用，直接复用SSB1448及两版神里绫人数据。新测CPU成本较高、内存低于神里绫人；五次短调用重复处理参考条件，不能推广到旧版App分段或与10月22日不同条件的三步数据直接比较。参数身份、测量值、原速／1.5倍独立样音由[本轮记录](../../../app/build/outputs/zipvoice-cost-20261113/README.md)维护；未改产品或做手机温耗验证。


## 13. 现成蒸馏BERT替换与同文试听（2026-11-13）

用户要求实际生成并比较耗时，音频提供文件链接。本轮复用Voine v2.0.0的约32MB中文蒸馏MNN，保留原1.1前端的特征使用方式及同一神里绫人声学权重；实际输出成功，桌面内存明显下降、同文耗时约下降16%，但音长也改变约4.8%，未宣称听感无损或手机收益。新版本分模块记录显示主要成本在Flow／Decoder合组；精确数值、原速及倍速新旧下载链接、适配方式与证据由[本轮交付](../../../app/build/outputs/ayato-distilled-cost-20261113/README.md)维护。未采用Voine2.3 JNI额外归一化、未改声学量化或运行精度，未接入产品。
