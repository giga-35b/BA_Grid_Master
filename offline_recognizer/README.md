# BA Grid Master 离线识别器

这是用于电脑端快速验证的完整识别管线。默认入口执行 App 的生产 Kotlin CV 源码并附加仅电脑端启用的对称相位守卫和跨格剪影优先恢复；加 ``--exact-app`` 可关闭这两个实验层，获得除 OCR 后端外流程、采样、取整和阈值一致的严格 App 基线。原纯 Python 实现保留为显式实验后端。

覆盖阶段包括：棋盘与托盘定位、Finish/规格/数量、逐格状态、背景模型、边缘证据、全盘剪影、物品类型、局部贴图匹配、合法摆放、碎片补全。详细等价边界和调参流程见 [PARITY.md](PARITY.md)。

## 使用

安装依赖：

```powershell
python -m pip install -r offline_recognizer/requirements.txt
```

使用带本地相位守卫的管线识别单张图片（默认）：

```powershell
python -m offline_recognizer analyze path\to\image.jpg --out outputs\offline-recognizer\single
```

批量运行仓库中的历史数据集：

```powershell
python -m offline_recognizer dataset --root dataset --out outputs\offline-recognizer\dataset
```

关闭本地相位守卫、严格复现当前 App：

```powershell
python -m offline_recognizer dataset --root dataset --exact-app --out outputs\offline-recognizer\exact-app
```

运行原纯 Python 实验版：

```powershell
python -m offline_recognizer experimental analyze path\to\image.jpg --out outputs\offline-recognizer\python-experiment
```

比较 App 基线与 Python 实验版：

```powershell
python -m offline_recognizer.parity_audit path\to\image.jpg --out outputs\offline-recognizer\parity-audit
```

只验收棋盘定位，不运行后续识别：

```powershell
python -m offline_recognizer.board_audit --out outputs\offline-recognizer\board-audit --overlays all
```

只运行少量回归样本：

```powershell
python -m offline_recognizer.smoke
```

对一份已有的 App parity `results.json` 运行预置活动贴图审计：

```powershell
python -m offline_recognizer.event_template_match `
  outputs\offline-recognizer\bounded-line-tray-full-v4-20260913\results.json `
  --out outputs\offline-recognizer\preset-template-match
```

该阶段按已识别规格把每张可见贴图只与五个活动中相同规格的模板比较，再以至少两张可见卡的同活动证据作联合确认。Finish 卡不参与投票；活动确认后才可按其规格推断对应原图。当前输出是审计结果，不改写上游规格、抠图或 App 识别结果。

默认单图/批量模式生成 `results.json`、`summary.json`、`summary.csv`、`source-manifest.json` 和 JVM 日志。所有标注图平铺到同一个 `annotated` 目录，文件名包含原数据集路径信息以避免重名；标注字号至少为旧版默认字体的两倍。

棋盘定位验收清单位于 [board_expectations.json](board_expectations.json)，当前基准结果和已知限制见 [BASELINE.md](BASELINE.md)。