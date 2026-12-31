# SMS 与通话记录备份权限可行性

检查日期：2027-01-01  
目标平台：Android 16 / API 36；应用当前 targetSdk 36。

## 结论

短信和通话记录备份在普通第三方应用中存在系统级权限门槛，不能把“声明权限 + 弹出运行时授权框”当作可交付方案。

- `READ_SMS` 是 hard-restricted permission。Android 文档明确说明，安装器必须将其加入 allowlist，应用才能持有该权限。
- `READ_CALL_LOG` 同样是 hard-restricted permission，也需要安装器 allowlist。
- Google Play 对短信和通话记录权限另有默认处理程序政策：通常要求应用成为默认短信或默认电话处理程序，除非符合政策列出的例外。
- 仅通过普通 APK 侧载安装，不应假定系统安装器会为本应用 allowlist 这些权限；即使清单声明权限，查询 Provider 仍可能失败。
- 不应为了“备份功能”诱导用户把 LocalKeep 设为默认短信/电话应用。LocalKeep 并不承担完整短信收发或电话拨打核心职责。

## 对 LocalKeep 的产品决策

1. 不在当前版本直接添加 `READ_SMS`、`READ_CALL_LOG` 权限或空壳备份入口。
2. 保留产品规划中的短信/通话记录目标，但将其标记为“受系统安装来源、角色及权限策略限制，暂不承诺普通安装包可用”。
3. 先完成不依赖特殊角色的文件、媒体、APK、联系人备份恢复主线。
4. 后续如要支持短信/通话记录，先确定合法且可实际授予权限的发行/安装路径，再设计对应 UI 和真机验证；不得用 Shizuku、ADB、Root、隐藏 API 或其他方式绕过限制。
5. 若当前安装环境无法取得权限，界面应明确说明原因并禁用操作，不得显示虚假的成功状态。

## 官方依据

- Android Manifest.permission API：`READ_SMS` 与 `READ_CALL_LOG` 的定义及 hard-restricted 说明。  
  https://developer.android.com/reference/android/Manifest.permission
- Android：Permissions used only in default handlers。  
  https://developer.android.com/guide/topics/permissions/default-handlers
- Android：Request runtime permissions。  
  https://developer.android.com/training/permissions/requesting

## 当前实现状态

截至本文件更新时，AndroidManifest 尚未声明 `READ_SMS` 或 `READ_CALL_LOG`；代码中也尚无短信、通话记录备份引擎。这是有意保持最小权限，而非遗漏后仍假装支持。
