# 项目文档入口

先了解当前需求、功能和实际调用路径；历史计划用于解释过去的决定，不自动变成今天的任务。当前讨论和工作以用户最新要求为准。

## 按任务阅读

| 需要做什么 | 先读哪里 |
| --- | --- |
| 捡起项目、了解功能/交互/代码结构 | [current-state.md](current-state.md) |
| 接续10月16日全流程体验排查与优化 | [已批准实施计划](superpowers/plans/2026-10-16-app-experience-stability.md)：阅读与听书交接、正式分段预取播放、音质／连续播放／15分钟验证及迁移回退；当前状态与交付仍由 [current-state.md](current-state.md) 汇总 |
| 讨论需求或后续方向 | [current-state.md](current-state.md) 中的需求、能力边界和建议；区分已确认与待选择 |
| 查看在线搜书、整本下载与 Android 验收 | [Android 首版实施与实测](superpowers/plans/2026-12-03-online-book-download.md) · [首版设计与书源实测](superpowers/specs/2026-12-02-online-book-download.md) · [本地 H5 交互预览](superpowers/specs/assets/2026-12-03-online-book-prototype.html) |
| 修改代码或安排较复杂的工作 | [协作约定](knowledge/agent-operating-agreements.md)，再读当前状态中相关入口 |
| 诊断已知症状或修 bug | [bug 索引](knowledge/bugs/INDEX.md) 中匹配记录，再核对当前代码和直接证据 |
| 导入/标题/章节切分 | 当前状态中的解析说明 → `ImportCoordinator` / `ChapterParser` 及其测试 |
| 翻页/滚动/目录/设置 | 当前状态中的交互表 → `ReaderScreen` 及对应组件、定位和分页逻辑 |
| 复测分页单手轻拨和翻页动画 | [两种手势的对照轨迹、动画开关与回归记录](superpowers/plans/2026-11-30-one-handed-page-turns.md) |
| 屏蔽文本、批量撤销和听书跟随 | [全局规则、原文位置与离线实播的复测](superpowers/plans/2026-11-30-global-text-blocking.md) |
| 听书/音色 | 当前状态中的离线听书 → `ReaderTtsService` / `OfflineReaderTtsEngine`；资源准备见[离线声音依赖](knowledge/offline-voice-dependencies.md) |
| 优化离线听书的长句起播和短应答节奏 | [12 月 2 日分块播放实施与验收计划](superpowers/plans/2026-12-02-offline-tts-chunked-playback.md) |
| 排查连续短句后的停顿 | [12月1日七类样本、起读与恢复断供、语义留白和实录](superpowers/specs/2026-12-01-dense-dialogue-playback.md)；[11月24日《日化人生[科研]》第4章原包复现与预取修复](superpowers/plans/2026-11-13-ayato-continuous-playback.md#11月24日连续短问句接长句复测) |
| 接续10月24日符号与停顿优化 | [正式计划与执行记录](superpowers/plans/2026-10-24-listening-symbols-and-pauses.md)：未知内容局部降级、ICU自然分段、语义PCM停顿、连续音轨与异步保存；最终状态由[当前概览](current-state.md)汇总 |
| 接续Piper替换ZipVoice | [10月22日已批准实施计划](superpowers/plans/2026-10-22-piper-listening-replacement.md)：完整中文与分段协同、C/F双声、资源清理及回退、模拟器候选与真机后补；[讨论稿](superpowers/specs/2026-10-22-piper-listening-replacement.md)保留来源与取舍 |
| 继续研究离线朗读、低计算及发热替代路线 | [10月21日离线TTS调查](superpowers/specs/2026-10-21-offline-tts-landscape.md)：中文模型、真实阅读器实现、移动端运行时与NPU、行业离线SDK；这是可行性报告，不是已经选定或验收的替代引擎 |
| 接续11月11日至13日Argon建议与离线音色试验 | [模型与Android框架复核](superpowers/specs/2026-11-11-offline-tts-options-review.md)：第6节为192候选比较，第7节为Bert-VITS2-MNN技术试听，第8节为低成本试听检索，第9节为guetLzy实际出音，第10节为该系列16声比较与Top3，第11节为神里绫人MNN转换后桌面成本，第12节为ZipVoice四步完整参考同文复测，第13节为现成蒸馏BERT替换及试听；不代表已批准换引擎，当前选择见概览 |
| 接续9月23日发热优化 | 先看[当前状态](current-state.md)：10月16日因短参考失真反馈恢复三步完整参考；[历史阶段交接](knowledge/2026-09-23-offline-tts-thermal-handoff.md)保存全部已试路线、真实温耗边界与当时试用交付，详细过程再读其链接计划 |
| 构建、设备、语料与验证工具 | [项目 README](../README.md)、[环境与验证操作说明](knowledge/gradle-android-environment-troubleshooting.md) |
| 查询历史决定 | [开发历史](knowledge/2026-04-android-reader-development-cycle.md)，需要时再读 `superpowers/specs` / `superpowers/plans` |

简单问答不要求加载全部项目文档。继续同一任务、上下文压缩或出现新证据时，只刷新缺失或受影响的内容，不重复读全套历史。

## 事实与文档职责

发生冲突时，先看当前代码、实际入口、可重复的运行/测试证据，再看当前状态和稳定操作说明；旧计划、讨论和历史通过记录不能覆盖当前事实。测试必须注明证明范围：模拟引擎不证明真机音色，Activity 重建不证明进程重建，文档检查不证明 APK 可以运行。

| 文档 | 维护内容 |
| --- | --- |
| 本页 | 阅读路由和文档职责，不复制完整功能表 |
| [current-state.md](current-state.md) | 唯一的当前项目概览：需求、功能/交互、实现边界、开放问题及明确标注的建议 |
| [协作约定](knowledge/agent-operating-agreements.md) | 跨任务稳定的工作规则，不存临时优先级和历史任务目标 |
| [环境操作说明](knowledge/gradle-android-environment-troubleshooting.md) | 会反复使用的构建、设备、语料路径与故障处理经验 |
| [bug JSON 与索引](knowledge/bugs/INDEX.md) | 单个已确认问题或有价值调查的症状、原因、状态、证据与修复；索引只负责检索 |
| `superpowers/specs` / `superpowers/plans`、开发历史 | 方案、取舍及本轮执行证据；完成后保留历史身份，项目最新结论由当前状态页汇总 |

同一事实只维护一个权威位置，其他文档链接过去。变更功能时更新当前状态受影响部分；修复已确认问题时更新匹配的 bug 记录和索引。普通项目了解、讨论或文档整理不要求为了流程新增 bug。

## 讨论与记录方式

- 先写本轮对象、代码/资料基线、用户已确认需求；再写事实、推断和待讨论选择，避免把建议写成已经批准的功能。
- 小讨论继续写入当前概览对应部分。只有内容明显需要独立阅读时才新增讨论稿，并从本页或概览链接；结论确定后更新当前状态，讨论稿保留历史身份。
- 证据只保留能解释结论的命令、输入/结果摘要和限制。临时脚本、完整日志、编译产物不进入文档目录；单次诊断文件放临时目录，用完清理。
- 完成前检查整体一致性、链接、重复事实、过期状态和意外文件。文档变更只做文档所需检查，不触发产品全量测试。

本次治理更新借鉴了 [new_ime 文档入口](/Users/longshengxi/proj/new_ime/docs/README.md) 的按任务路由、单一事实来源、当前与历史分离、增量验证原则。2026-09-11 第一阶段实施起，正式采用适合本项目的一次性验收代码预算、验证准入与委派边界，唯一规则源见 [协作约定](knowledge/agent-operating-agreements.md)。new_ime 的业务规则及多仓库发布流程不适用于本项目。
