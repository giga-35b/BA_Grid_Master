# 2026-09-15 手机性能测试包

产物：`app/build/outputs/apk/nondebug-perf-20260915/BA_Grid_Master-1.3.0-alpha.1-nondebug-perf-20260915.apk`

- VersionName 1.3.0-alpha.1 / VersionCode 15，包名 com.bagridmaster.app。
- Release 构建；Debuggable=false，TestOnly=false；57005824 bytes。
- SHA256：620945D5D8F20FB3E2E819911A94E9E0E5B9B7FF1B833A08D80554F66D6F539A。
- 使用既有本地测试密钥签名，不是生产发布密钥。不能覆盖不同签名的正式包；未安装到手机。
- 包含本轮生产 Kotlin 三卡物品栏定位修复，不使用 Python 恢复。

## 新开关

设置 → 截图与识别 → 启用活动预置物品贴图，默认打开，持久保存，下次识别生效。
两条入口（悬浮捕获/相册、首页手动选图）均传递此设置。
关闭时不构造/调用活动模板匹配器，不生成现场贴图归一化切块，不调用 LocalTemplateMatcher。
保留逐格识别、通用剪影、物品形状/颜色候选和真实边缘延伸补全；这些不等于贴图切块逐格比对。
本次关闭不会修改上一次已显示结果，需重新识别。诊断备注记录关闭状态。

## 明确未包含的内容

本包基于现有生产 CvAnalysisEngine。OfflinePresetBoardMatcher 等本地测试管线的预置棋盘碎片匹配优化尚未迁移到生产；本包不能用来衡量该新算法的手机性能。

按用户允许的暂停条件，本次不实现前瞻步数滑块、不更改开局表：
当前代码和 docs/STRATEGY.md 仅定义固定的两步目标
`P(本步命中) + 0.78 * max P(本步落空且下一步命中)`，
没有无限前瞻求解器或已验证的无限前瞻开局表。
需要用户确认“步数”是否含当前步、无限模式的收益目标/终止条件，再实现并生成开局表。

## 验证

- TemplateMatchingSwitchTest 2 项：默认打开；真实碎片样本关闭后无切块匹配，仍保留几何补全，再开启结果恢复。
- LocalTemplateMatcherTest 8 项，BoardStrategySolverTest 11 项，ThreeCardTrayLocatorTest 3 项；共24项通过。
- assembleRelease / assembleDebug 和 release lint vital 通过；未跑全量数据集。
- Package-NonDebugTest.ps1 完成签名、manifest 标志、版本、16KB 对齐验证。

建议在同一截图分别开/关开关测试，并区分首次模板加载与后续热运行耗时。未实测手机时延。
