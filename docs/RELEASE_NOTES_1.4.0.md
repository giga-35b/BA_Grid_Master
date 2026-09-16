# BA Grid Master 1.4.0

- 版本：`1.4.0`（versionCode `17`）
- 构建类型：正式 Release，必须使用项目正式证书签名
- 默认策略：有限前瞻的额外步数为 `0`，即在既定时间与节点预算内尽量搜索到最大完整深度

## 主要更新

- 同步优化后的棋盘、左下物品信息、格子状态、剪影和物品碎片识别管线。
- 已知活动可使用规范预置贴图进行高 Alpha 核心、颜色、纹理与边缘联合匹配；保留未知活动的通用回退路径。
- 改进不同设备和低分辨率截图上的棋盘及物品栏初次定位。
- 增加可调多步前瞻、预算内无限深度搜索和开局策略表；默认使用预算内无限深度。
- 预置活动识别总开关默认开启，关闭后同时停用相关预置碎片匹配。

## 发布前校验

正式签名脚本会运行单元测试、Lint 和 Release 构建，并校验包名、版本、证书、non-debug/testOnly 状态与 ZIP 对齐。发布时还应核对脚本输出：

- `Package`: `com.bagridmaster.app`
- `VersionName`: `1.4.0`
- `VersionCode`: `17`
- `Debuggable`: `False`
- `TestOnly`: `False`
- `Bytes`: `57077917`
- `APK SHA-256`: `2C0A0CDBA6194D4BD83D7DED28522FAD97EE38304E2CA61CA05510556BA562AD`
- `CertificateSHA256`: `72ADAB147BC41A86674E1CB3A921063572A80C786D9226EBE19DD760C0958FEE`
