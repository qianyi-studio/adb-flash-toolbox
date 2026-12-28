# ADB工具箱（AdbFlashToolbox）

面向 Android 车机/设备的手机端无线 ADB 小工具，供个人技术研究与交流使用。

## 免责声明（务必先读）

本工具仅通过无线 ADB 执行命令，自动尝试 `adb root` 临时提权；**不附带任何 recovery 或固件镜像**，镜像由使用者自行选择。

本工具仅供个人技术研究交流使用。临时提权存在不稳定、中途权限丢失风险，镜像适配、设备兼容性无法保证。所有刷写操作存在变砖风险，操作产生的一切后果由使用者自行承担，开发者不承担任何责任。

## 功能

- 输入设备 IP / 端口，通过无线 ADB 连接并读取设备信息与当前身份；
- 请求 `adb root`，断开后重连校验是否 `uid=0`；
- 选择本地镜像：本地 MD5 校验 → 推送设备 → 设备端 MD5 比对；
- 两端 MD5 一致后才允许 `dd` 写入 recovery 分区，并回读镜像所占块做回读比对；
- 全程日志实时展示；任一校验未通过即中止，不写入任何分区。

## 源码结构

```
app/src/main/java/com/adb/flash/        自研代码（GPL-3.0）
├── MainActivity.kt                     界面与交互
├── adb/AdbClient.kt                    ADB 连接薄包装层
├── adb/AndroidBase64.kt                AdbLib Base64 适配
├── adb/ShellResult.kt                  shell 命令结果
└── flash/FlashEngine.kt                刷机流程引擎
app/src/main/java/com/cgutman/adblib/  AdbLib 本地源码（BSD-3-Clause）
app/src/main/assets/licenses/           第三方许可证与署名声明
gen_icon.py                             自研启动图标再生脚本
```

## 第三方组件与署名

- **AdbLib** — © 2013 Cameron Gutman（cgutman），BSD-3-Clause。
  本地源码包 `com.cgutman.adblib`，许可证全文见
  `app/src/main/assets/licenses/LICENSE-AdbLib-BSD-3-Clause.txt`。
  对 AdbLib 的少量本地改动（原始帧写出、流 ID 访问器）已在源码内标注。
- **运行时基础库**（Apache-2.0，版权归各自原作者所有）：
  `androidx.core:core`、`org.jetbrains.kotlin:kotlin-stdlib`、`org.jetbrains:annotations`。

完整清单见 `app/src/main/assets/licenses/THIRD_PARTY_NOTICES.txt`。

## 开源协议

- 自研代码以 **GNU GPL-3.0** 协议开源，全文见根目录 `LICENSE`；
- AdbLib 部分按 **BSD-3-Clause** 提供；再分发时须保留对应许可证与原作者署名。

## 合规边界

- 不包含任何第三方成品 APK 的反编译 dex / so / 二进制 / 图标 / 资源 / 文案 / 类名；
- 开源版本**不随附**提权漏洞利用程序（exploit）的二进制及其源码；
- 不附带 recovery / 固件镜像；
- 开源发布物不含签名密钥、私密配置与已编译成品 APK。

## 构建

环境要求：JDK 17、Android SDK（compileSdk 35）、Gradle 8.x。

```bash
# 打 debug 包（无需签名密钥）
gradle :app:assembleDebug

# 或使用脚本（路径由环境变量 JAVA_HOME / ANDROID_SDK_ROOT 提供）
./build.sh
```

发布 release 包需自备 `keystore.properties` 与签名密钥（该文件与 `*.jks` 均不纳入版本管理）。

## 风险提示

刷写分区存在变砖风险；提权结果依赖设备固件是否放行，工具不保证一定能取得 root。请先确认设备已有可回退的兜底方案，谨慎操作。
