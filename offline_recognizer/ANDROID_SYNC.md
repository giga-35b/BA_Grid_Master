# 验证结果同步到 Android 的指南

默认 App parity 直接执行生产 Kotlin；本文只描述 Python 实验规则同步回 App 的步骤。

## 对应模块

| 离线管线 | Android 主要对应位置 |
|---|---|
| 棋盘定位 | `vision/GameVisionDetector.kt` |
| 卡片与规格 | `vision/GameVisionDetector.kt` |
| 数量 OCR | `vision/MlKitInventoryCountRecognizer.kt` |
| 格子状态 | `vision/GameVisionDetector.kt` |
| 物品种类 | `vision/BoardObjectRecognizer.kt` |
| 摆放与延伸 | `vision/FragmentCompletionPlanner.kt`、`vision/LegalObjectPlacements.kt` |
| 剪影 | `vision/WholeBoardSilhouetteMatcher.kt`、`vision/BoardObjectRecognizer.kt` |
| 探索门控 | `analysis/LitObjectExplorationGate.kt` |

## 同步前检查

- 离线变更已记录在 `CHANGELOG.md`。
- 正样本改善，且指定负样本没有新误报。
- 已区分算法结构变化与仅对桌面 Python 有效的实现细节。
- 阈值使用相同量纲；图像缩放、采样步长和颜色空间差异已换算。
- 输出证据足以在 App 调试信息中解释结果。
- 未把计划摆放写回实际观测状态。

## 同步记录要求

主对话同步 App 时，应在对应变更日志条目后补充：

```text
Android 同步状态：未同步 / 已同步 / 部分同步 / 已回滚
Android 提交或版本：
Kotlin 修改位置：
设备验证样本：
与离线结果差异：
```

不要因为离线实验成功而自动升级 App 版本、构建 APK 或推送 GitHub；这些都是独立授权步骤。


## 2026-09-12 Finish 暗化点阵恢复（尚未同步）

离线层已验证但尚未进入 Android 生产代码。后续若同步，应整体移植以下行为：

1. `isFinished`、`remainingCount` 与 `shape` 独立保存；Finish只固定数量为0，不清空或跳过规格。
2. Finish首次规格为空或低置信时，以暗化面板模式重新拟合点阵。
3. 暗化候选优先完整、等距且合法的格点阵列，不能让裁掉一行/列的高置信子面板胜出。
4. Finish规格仍为空时，也允许触发托盘候选重搜。
5. 当前验证没有调整颜色阈值；不要只移植“降低亮度阈值”，否则会增加卡片纹理假点。

本地结果位于 `outputs/offline-recognizer/finish-footprint-recovery-full-v2-20260912/`。同步状态：未同步；App版本、APK和GitHub内容均未改变。

## 2026-09-12 生产同步完成：1.3.0

- 状态：已同步。
- Kotlin位置：`GameVisionDetector.kt`、`BoardPhaseEvidence.kt`、`InventoryRecognitionRecovery.kt`、`TemplatePreviewNormalizer.kt`、`CvAnalysisEngine.kt`。
- 已同步范围：棋盘相位守卫、托盘候选恢复、相对点阵与Finish暗化规格、贴图框恢复、等比抠图与切块。
- 保留差异：Android数量OCR继续使用ML Kit；桌面仅替换OCR后端，不改变数量裁区和Finish归零逻辑。
- 全量对照：58条核心结构字段差异0，676个预览/切块哈希差异0。
- 生产对照结果：`outputs/offline-recognizer/production-sync-1.3.0-exact-full-v2-20260912/production-vs-local-baseline.json`。
## 2026-09-13 预置活动贴图匹配生产同步完成：1.3.0

- 状态：已同步；版本保持1.3.0（versionCode 14）。
- Kotlin位置：vision/EventTemplateMatcher.kt、analysis/CvAnalysisEngine.kt、analysis/AnalysisContracts.kt、debug/DebugAnnotations.kt、debug/DebugAnnotationRenderer.kt、debug/RecognitionDebugStore.kt。
- 资源：app/src/main/assets/event_templates/library.json及35张活动原图，已核验全部进入APK。
- 一致性：生产与离线均使用16px/格、同一5项权重、同一1px微移和0.60/0.52/0.64/0.055联合阈值；全量59图的状态与活动分布一致。
- 保留差异：Kotlin使用Android/桌面双线性采样，Python参考实现使用Pillow重采样；不要求像素级一致，当前事件级输出一致。OCR仍沿用Android ML Kit。
- 调试可见性：生产调试预览和导出图左上显示活动、分数、票数、差距、耗时与逐卡候选/关联；详细报告增加独立章节。
- 测试包：app/build/outputs/apk/nondebug-event-template-v1/BA_Grid_Master-1.3.0-nondebug-event-template-v1.apk，SHA-256 53D49D7F5366183C5543241E1B89EA0E1589BB4127FE7AFF67649D3573039560；不可调试、非TestOnly，未发布GitHub。
## 2026-09-13 活动四行摘要与屏幕覆盖同步完成：1.3.0

- 状态：已同步；版本保持1.3.0（versionCode 14）。
- 生产调试标注与实时覆盖共用EventTemplateOverlayText四行格式化器；OverlayService和GameOverlayImageRenderer均受同一设置控制。
- 设置：showEventTemplateOverlay默认true；eventTemplateOverlayTextSp默认10.5，范围8–20sp。
- 第二轮9张origin全部通过棋盘/三卡/数量/Finish/活动匹配验证，marked参考图不进入识别。
- 测试包：app/build/outputs/apk/nondebug-event-template-overlay-v3/BA_Grid_Master-1.3.0-nondebug-event-template-overlay-v3.apk，SHA-256 BD8FCF552529DA2CD707A5C55E34DDC551D647FBCAC5D6224E7B769936352CB6。
