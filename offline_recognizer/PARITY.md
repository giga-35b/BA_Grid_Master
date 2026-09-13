# App CV 等价基线

## 等价定义

离线入口不是对 Kotlin 的近似重写，而是在 JVM 单元测试进程中直接编译并执行 App 的生产 CV 源码。默认在其输出上启用仅电脑端存在的对称相位守卫、跨格剪影优先恢复和托盘/点阵相对几何恢复；使用 ``--exact-app`` 可关闭这三个实验层，得到未修改 App 的严格基线。以下阶段与 App 共用实现和参数：

1. 黑边与有效画面检测。
2. 9×5 棋盘定位、正方形网格拟合、候选相位选择。
3. 左下托盘定位、三卡裁剪、Finish 和矩形规格识别。
4. 45 格状态、一次性背景学习、周期覆盖背景、边缘延伸和边缘占用。
5. Finish 全盘剪影匹配与漏格修正。
6. 点亮物品分组、外观类型候选。
7. 局部贴图匹配、合法摆放、断裂碎片合并和补全建议。

因此，这些阶段不存在“两份常量手工保持一致”的问题。`source-manifest.json` 保存所有生产源文件的 SHA-256 和可抽取的 `const val`，每次结果都能追溯到具体 App CV 源码。

唯一已知例外是 OCR：App 使用 ML Kit，电脑端使用 `InventoryCountOcr`。两端数量框裁剪和 Finish→0 规则一致，但文字识别器及其置信度不作等价声明。OCR 结果不会改变上述大部分 CV 中间证据。

## 两个后端

- 默认本地管线：生产 Kotlin CV 加仅电脑端启用的相位守卫、剪影优先恢复和托盘/点阵相对几何恢复。
- `--exact-app`：关闭全部本地实验恢复层，作为判断 App 当前真实行为的严格基线。
- `experimental`：原来的纯 Python 实验算法，只用于快速试验；除非差异报告通过，否则不得称为已同步。

## 命令

默认本地管线单图：

```powershell
python -m offline_recognizer analyze image.jpg --out outputs\offline-recognizer\app-parity-single
```

默认本地管线批量：

```powershell
python -m offline_recognizer dataset --root dataset --out outputs\offline-recognizer\app-parity-dataset
```

严格复现当前 App（关闭全部本地恢复层）：

```powershell
python -m offline_recognizer dataset --root dataset --exact-app --out outputs\offline-recognizer\exact-app
```

纯 Python 实验版：

```powershell
python -m offline_recognizer experimental analyze image.jpg --out outputs\offline-recognizer\python-experiment
```

逐阶段比较两个后端：

```powershell
python -m offline_recognizer.parity_audit image.jpg --out outputs\offline-recognizer\parity-audit
python -m offline_recognizer.parity_audit --root dataset --out outputs\offline-recognizer\parity-audit-full
```

## 调参和同步工作流

1. 先用 `--exact-app` 保存严格 App 基线，再保存默认本地实验层输出。
2. 在 Python 实验版验证新思路，并运行 `parity_audit`；报告会并排输出大字号标注图，并比较棋盘、托盘、卡片、Finish、格子状态和对象集合。
3. 明确哪些差异是预期修复，哪些是意外漂移。
4. 把已验证的流程和阈值移植到对应 Kotlin 文件。
5. Kotlin 同步后再跑 `--exact-app`；默认本地实验层用于验证尚未同步的候选修复。
6. 运行 App 单元测试和历史数据集回归后，才进入 APK 实机验证。

若实验涉及状态（例如 Finish 卡沿用之前的贴图），批量命令可加 `--stateful`，并保证输入按同一局游戏的时间顺序排列。无先前帧时，任何实现都无法凭单张 Finish 图恢复被横幅遮住的贴图真值；这种输入条件必须在结果中保留。
