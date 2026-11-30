# 第三方代码、制品与许可

ZakoCoder 自有代码使用根目录 Apache-2.0。第三方许可证不因本项目许可证改变，`example/` 不属于构建或发行内容。

## 可复用终端基础库

来源：https://github.com/termux/termux-app ，固定提交 `8629e632fcb95da272221be327db653fb24befe9`。仅包含 `terminal-emulator/src` 和 `terminal-view/src`，不包含 Termux 应用模块或 Operit 业务界面。

上游 LICENSE.md 明确将这两个库列为 Apache-2.0 例外。各目录的 `UPSTREAM-LICENSE.md`、`LICENSE-APACHE-2.0` 和源码版权头保留原声明。改动记录见 [third_party/README.md](third_party/README.md)：本仓库 Gradle/NDK 配置，以及使用 ParcelFileDescriptor 公共 API 管理 PTY 描述符，避免 Android 隐藏字段反射。

## 终端字体

JetBrains Mono Regular **2.304**，官方来源 https://github.com/JetBrains/JetBrainsMono ，标签 `v2.304` 对应固定提交 `cd5227bd1f61dff3bbd6c814ceaf7ffd95e947d9`，上游路径 `fonts/ttf/JetBrainsMono-Regular.ttf`。原始字体未修改，273,900 字节，SHA-256 `a0bf60ef0f83c5ed4d7a75d45838548b1f6873372dfac88f71804491898d138f`。

JetBrains Mono Bold **2.304**，与 Regular 相同官方固定提交，上游路径 `fonts/ttf/JetBrainsMono-Bold.ttf`。原始字体未修改，277,828 字节，SHA-256 `5590990c82e097397517f275f430af4546e1c45cff408bde4255dad142479dcb`；随 APK 的 `assets/fonts/JetBrainsMono-Bold.ttf` 离线提供，用于终端默认字体。

SIL Open Font License 1.1；原始版权与完整许可证保存在 APK 的 `assets/licenses/JetBrainsMono-OFL.txt`，摘要 `30f0c136e3c88e422d0791acd97238870f9054a9729bc34cf2ff0d4ed8cac4ad`。字体本体在 `assets/fonts/JetBrainsMono-Regular.ttf`，随 APK 离线提供，不在运行时下载。终端按单元格绘制，不启用编程连字；不依赖 Nerd Font 图标。关于页列出字体与许可。

## Sora 原生代码编辑器

官方来源 https://github.com/Rosemoe/sora-editor ，使用 Maven Central 的 `io.github.rosemoe:editor:0.24.7` 、`io.github.rosemoe:language-textmate:0.24.7` 和 `io.github.rosemoe:editor-lsp:0.24.7`，源码标签 `0.24.7` 对应提交 `ab9f2cb23aeb30ae42f0ad9e32b281c6bdbcbfc9`。不修改上游库，不引用 example。App 通过 AndroidView 适配，词法规则及主题为本项目自写。

| 制品 | SHA-256 |
| --- | --- |
| editor-0.24.7.aar | `cdfdacdb3ac8605b190768d93f504935400c9aa37b773dc6f6c840311faf2b4c` |
| editor-0.24.7-sources.jar | `bed28a8d9bb171fb0f2bdea97e4ab2308628d01a56f8e65f4a0f014619d280a1` |
| editor-lsp-0.24.7.aar | `343ffa38a6be6c64889479997cda160b35ea6f4e452275dc1146ba6eb5e5fe70` |
| language-textmate-0.24.7.aar | `eca50e81595cd4cf1f677cca12c5fa2203d6051eaf87dabc7e7489413dd098f1` |
| language-textmate-0.24.7-sources.jar | `14a9644e32f4ba6d75dd95348c233e2d3e4696ea5121cc17daee8def62c62e93` |

Sora 声明 LGPL-2.1（源码头允许后续版本），原始许可证保存在 APK `assets/licenses/SoraEditor-LGPL-2.1.txt`。language-textmate 内含 TM4E，源文件保留 EPL-2.0 头，完整 EPL 保存在 `assets/licenses/TM4E-EPL-2.0.txt`。对应源码可从以上固定提交及 Maven 同版本 `-sources.jar` 获取，原版权头未改变。公开发行需随本项目构建输入提供依赖对应源码和可重新构建/链接的方法，不将本项目 Apache-2.0 当作第三方代码许可；Beta 的对应源码入口和设备边界按发布流程核对，稳定版仍需补齐最终真机与升级证据。

TextMate 传递依赖包括 Gson 2.14.0（Apache-2.0）、JCodings 1.0.64、Joni 2.2.7（MIT）、SnakeYAML Engine 3.2（Apache-2.0）、JDT annotations 2.4.100（EPL-2.0）。来源及许可随 Maven POM/JAR 保留；LSP 模块用于连接用户在本机 Ubuntu 按需安装的语言服务器，不使用云端补全。新引入的 AndroidX/Kotlin 依赖继续遵循各自声明。

LSP 新增传递依赖 Eclipse LSP4J 1.0.0（`org.eclipse.lsp4j` 与 `org.eclipse.lsp4j.jsonrpc`），来源 https://github.com/eclipse-lsp4j/lsp4j ，许可证 EPL-2.0，正文随 APK 中现有 `assets/licenses/TM4E-EPL-2.0.txt` 提供。对应 Maven 同版本源码包可获取源码；未修改上游制品。两个 JAR 的 SHA-256 分别为 `ccd78893facc6bfcc359d56cba05d3d5b85eb41e4c40d4b4215ca45db5f416d9` 和 `9647feb0524bf763c878e12ab878a684102b81cccb3f77feecbec709d54f9bbb`。

按需下载的语言服务器不打包进 APK：Python LSP Server 1.13.1（MIT，https://github.com/python-lsp/python-lsp-server ）及 Pyflakes 3.4.0（MIT，https://github.com/PyCQA/pyflakes ）；TypeScript Language Server 4.4.0（MIT，https://github.com/typescript-language-server/typescript-language-server ）与 TypeScript 5.9.3（Apache-2.0，https://github.com/microsoft/TypeScript ）。安装保留 pip/npm 分发包的许可证及依赖元数据，工具目录独立于用户工程；间接依赖由包管理器解析，不宣称完整锁定依赖树。

## 按需安装的其他语言服务

以下工具只在用户确认后下载到设备 Ubuntu，不内置 APK。安装保留原始版权、许可证及依赖元数据；公开上游源码的许可证不替代分发包中其他组件各自的声明。

| 组件 | 固定版本或版本来源 | 官方来源与许可 |
| --- | --- | --- |
| Eclipse JDT Language Server | **1.46.1**，发布制品 `jdt-language-server-1.46.1-202504011455.tar.gz` | `https://github.com/eclipse-jdtls/eclipse.jdt.ls/tree/v1.46.1`；下载 `https://download.eclipse.org/jdtls/milestones/1.46.1/jdt-language-server-1.46.1-202504011455.tar.gz`；EPL-2.0，所附组件保留各自声明。未修改服务代码。 |
| Kotlin Language Server | **263.7084.0**，Linux ARM64 官方独立分发 | `https://github.com/Kotlin/kotlin-lsp/releases/tag/kotlin-lsp/v263.7084.0`；下载 `https://download.jetbrains.com/language-server/kotlin-server/263.7084.0/kotlin-server-263.7084.0-aarch64.tar.gz`。公开仓库 Apache-2.0；官方明确分发包含闭源部分，不能将整个分发包称为 Apache-2.0 或完全开源，具体组件以分发声明为准。 |
| clangd / LLVM | Ubuntu 签名 APT 仓库的 `clangd`，准确版本由设备仓库决定 | `https://clangd.llvm.org/`、`https://github.com/llvm/llvm-project`；LLVM 主要采用 Apache-2.0 WITH LLVM-exception，Ubuntu 分包与所含组件按各自版权文件保留。 |
| gopls / Go | Ubuntu 签名 APT 仓库的 `gopls`、`golang-go`，准确版本由设备仓库决定 | `https://go.dev/gopls/`、`https://go.googlesource.com/tools`、`https://go.dev/`；主要采用 BSD-3-Clause，保留依赖及包内声明。 |
| rust-analyzer | **2026-10-26**，官方 GNU Linux ARM64／x86_64 发行 | `https://github.com/rust-lang/rust-analyzer/releases/tag/2026-10-26`；下载前缀 `https://github.com/rust-lang/rust-analyzer/releases/download/2026-10-26/`；MIT OR Apache-2.0，第三方依赖遵循各自许可。未修改二进制。 |
| Rust 工具链与源码 | Ubuntu 签名 APT 仓库的 `rustc`、`cargo`、`rust-src`，准确版本由设备仓库决定 | `https://www.rust-lang.org/`、`https://github.com/rust-lang/rust`、`https://github.com/rust-lang/cargo`；主要采用 MIT OR Apache-2.0，编译器附属组件和例外按原包声明保留。 |
| Dart Language Server | 复用下文 Flutter **3.47.9** 内的 Dart SDK **3.13.7** | `https://github.com/dart-lang/sdk`、`https://dart.dev/tools/dart-language-server`；不额外下载 SDK，许可、源码提交与分发方式沿用下文 Flutter／Dart 记录。 |

| 下载制品 | SHA-256 |
| --- | --- |
| JDT LS 1.46.1 `.tar.gz` | `f435fdf6db3aa0d1598ef0f11f80bb20e09e67009001382719c313eff07de02c` |
| Kotlin LSP 263.7084.0 Linux ARM64 `.tar.gz` | `450ab7c1d80e48106aa429b48cb4226d82ca12a8a2400447ae02386794780cac` |
| `rust-analyzer-aarch64-unknown-linux-gnu.gz`，2026-10-26 | `1b225c4c9ae329ca96e8a75a5bbcb5562a7f1d25c57c8b55d3e02299a3dbe836` |
| `rust-analyzer-x86_64-unknown-linux-gnu.gz`，2026-10-26 | `4c83773525f93b636ed79761389568b4d2a89c05fa7ecc440245032d49ad80ce` |

JDT LS 使用 Ubuntu `openjdk-21-jdk-headless`，明确选择 JDK 21 路径，保留安装前已有的 Java 工具路径（原自动选择会固定为手动模式；原来未安装时可使用 JDK 21 默认值）；OpenJDK 主要采用 GPL-2.0 WITH Classpath-exception，原包及附属组件声明以 guest `/usr/share/doc` 为准。Kotlin 独立分发包含 JetBrains Runtime **25.0.4.1+1-b601.61**（Linux GNU aarch64），来源 `https://github.com/JetBrains/JetBrainsRuntime`；JBR 主要采用 GPL-2.0 WITH Classpath-exception，保留分发包的 `jbr/legal/` 与 `license/`，不将附属组件统一归入单一许可证。

Kotlin 分发内容中的唯一配置调整发生在通过摘要校验的安装暂存目录：`bin/intellij-server.vmoptions` 最大堆从 2048 MiB 改为 1024 MiB、代码缓存从 512 MiB 改为 256 MiB，并关闭 OOM 堆转储；服务与 JBR 二进制未修改。Kotlin 当前仅提供 ARM64 安装入口，服务处于 Alpha，工程兼容与设备资源边界见 [语言服务](docs/LSP.md)。

APT 的 clangd、gopls、Go、Rust、JDK 和构建依赖不固定整个依赖树；准确已安装版本、版权、补丁和源码来源通过 guest `dpkg-query`、`/usr/share/doc/<package>/copyright` 及 APT source 元数据核对。安装服务不等于验证全部工程或手机架构；如另行分发运行环境、修改后的工具或镜像，仍需独立履行对应组件的通知及源码提供义务。

## PRoot 与 loader：仓库内源码自行编译

`native-runtime/prebuilt/<ABI>/` 同时保留本项目从下述固定源码自行编译的 ARM64 与 x86_64 产物，方便本地直接打包；原始许可和对应源码保持完整，CI 继续从源码重建并校验固定摘要。

`native-runtime/` 是独立构建子项目，包含完整未修改的源码归档、固定工具链清单、独立补丁、构建脚本、产物锁及测试；无需从 OperitTerminalCore 下载二进制。来源、准确摘要和分发要求见 [子项目说明](native-runtime/README.md)、[工具链锁](native-runtime/toolchain.lock.json) 和 [验证记录](native-runtime/VALIDATION.md)。

- termux/proot 提交 `b27d81a68d765f3462e807f4a14e01a03f8e89ea`：同一源码树编译 PRoot 与 `src/loader`，源文件为 GPL-2.0-or-later，原始 COPYING 保留。
- Samba talloc 2.5.0：库为 LGPL-3.0-or-later，包含原始源码和 libreplace 构建输入；构建工具遵循归档内各自声明。
- termux/libandroid-shmem v0.7，提交 `7f0bd7e25dbdd146265aff7c6a890029e374622d`：BSD-3-Clause。
- NDK r28c `28.2.13676358`、Android API 26、ARM64 / x86_64；静态链接 talloc/libreplace 和 shmem，动态依赖仅为 Android 系统库。PRoot 组合制品按 GPL-3.0-or-later 分发，loader 保留 GPL-2.0-or-later；不将本项目 Apache-2.0 当作第三方代码许可。

本地修改为 shmem 私有临时目录适配、错误返回及 PRoot 缺失头文件修复，均独立保存在 `native-runtime/patches/`。talloc 交叉编译答案及 PRoot 构建选项参考 termux/termux-packages 固定提交 `b9229f0be3ebdcad3f99ec1860e5512d32efeb02`，保留参考仓库完整许可声明（包脚本随对应包许可，基础设施为 Apache-2.0）。源码归档不引用 `example/`。

APK 的 `assets/licenses/` 保留 PRoot COPYING、GPL v3、talloc LGPL v3 和 shmem BSD 原文。公开分发二进制时，发布页须清楚链接本次不可变提交／标签的 GitHub **Source code** 完整归档；其中 `native-runtime/` 保留全部原始源码、补丁、构建脚本、工具链锁、交叉编译输入与许可，提供与 APK 对应的完整重建材料。不得只给出可变上游链接，也不得以限期 Actions Artifact 代替对应源码的持续提供。用户附件可仅含 APK 与校验摘要，许可及版权声明仍在 APK 和源码保留。

`python3 native-runtime/bundle_sources.py` 生成的独立源码包继续用于内部候选校验；发布前核对 GitHub 固定归档包含完整输入。历史 Operit 来源许可副本仅作为原验证制品记录保留，不代表当前使用其二进制。Beta 按明确的发布门槛及设备限制执行，稳定版仍需维护者审查；不因运行时替换自动发行。

## Ubuntu 基础系统

Full APK 新增分发 Ubuntu 基础系统；Lite 仍为用户在线下载或手动导入。来源为 Termux `proot-distro` **v4.18.0** 的 Ubuntu **24.04 Noble** 原始根文件系统，不是本项目编译的操作系统。Full 按所选 ABI 将原包放入 `assets/ubuntu-rootfs/<ABI>.tar.xz`；构建及安装均验证固定字节数和 SHA-256。准确 URL、大小、摘要、解包前缀以 [`runtime/artifacts.json`](runtime/artifacts.json) 及其 APK 内相同清单为准：

| ABI | 固定原包 | 字节数 | SHA-256 |
| --- | --- | --- | --- |
| arm64-v8a | `ubuntu-noble-aarch64-pd-v4.18.0.tar.xz` | 64,133,552 | `91acaa786b8e2fbba56a9fd0f8a1188cee482b5c7baeed707b29ddaa9a294daa` |
| x86_64 | `ubuntu-noble-x86_64-pd-v4.18.0.tar.xz` | 67,761,056 | `3a769bce23985effb504140d43b6ddd73dac9e261d1932894afa31de81e45414` |

固定下载入口为 `https://github.com/termux/proot-distro/releases/download/v4.18.0/` 加上述文件名；对应发行页为 `https://github.com/termux/proot-distro/releases/tag/v4.18.0`。上游生成方式见同标签的 `distro-build/ubuntu.sh` 及归档构建脚本；本项目不修改原归档字节，不裁剪 `/usr/share/doc/`、`/usr/share/common-licenses/`、`/var/lib/dpkg/status` 或 `/var/lib/dpkg/info/`。安装仅复用本项目记录的配置及就绪流程，不能将 ZakoCoder 的 Apache-2.0 当作这些软件包的许可。

2026-11-06 对两份固定归档的检查均发现 **185 个已安装二进制包**、182 个 `/usr/share/doc/*/copyright` 路径及 17 个 common-license 条目；不同二进制包可共享文档，并非每个包都对应一个独立版权文件。保留这些原始材料是技术分发要求，不代表已完成全部组件的逐项许可审查。其名称、二进制版本、架构、`Source` 名称与精确源版本记录于 [`docs/ubuntu-rootfs-packages.json`](docs/ubuntu-rootfs-packages.json)。清单从每份原包的 dpkg 状态生成；未设置 `Source` 时采用包名和版本，显式 `Source: name (version)` 则采用指定源版本。

### Ubuntu 对应源码入口

上述清单对应 **127 个源包／版本组合**，逐项记录 Ubuntu Launchpad 的版本页、source publication 和 `sourceFileUrls` 返回的 `.dsc`、原始源码归档及 Debian／Ubuntu 打包补丁链接。2026-11-06 已为全部 127 项查询到源文件 URL 元数据；这不是“已下载并校验全部对应源码”的证明。源版本入口为 `https://launchpad.net/ubuntu/+source/<source-name>/<source-version>`，例如 Bash 为 `https://launchpad.net/ubuntu/+source/bash/5.2.21-2ubuntu4`，glibc 为 `https://launchpad.net/ubuntu/+source/glibc/2.39-0ubuntu8.3`。

获取指定版本时下载同一 source publication 下 `.dsc` 列出的全部文件，保留原始源码、打包修改和构建元数据，并依 `.dsc` 的摘要验证；不能仅链接上游项目的最新分支。也可查询官方 API `https://api.launchpad.net/1.0/ubuntu/+archive/primary?ws.op=getPublishedSources&source_name=<name>&version=<version>&exact_match=true`，再对选中的 `self_link` 调用 `?ws.op=sourceFileUrls`。当前滚动 APT 源不保证保留旧源版本，因此不能把不指定版本的 `apt source` 结果当成本镜像对应源码。

Full 增加了实际随 APK 分发的包集合，不能沿用“仅在用户设备下载”的发行判断。完整源码归档的下载、摘要复核、持续可用性及各组件附加条件仍需发布维护者逐项确认；本记录及上游链接本身不构成已履行全部源码提供义务的法律结论。原始 rootfs 已携带包级版权／许可证与 dpkg 元数据，本次不另外改动 APK 通知资源，也不删改包内声明。后续 APT 安装的工具包仍由用户确认后单独获取，版本不属于本次固定基础系统清单。

## Ubuntu 内的 npm 兼容工具

用户显式安装 Node.js 工具包时，APT 安装 Node.js/npm、curl 与 CA 证书，然后下载官方 npm **10.9.4**，来源 https://registry.npmjs.org/npm/-/npm-10.9.4.tgz ，npm/cli 标签 `v10.9.4`，发布元数据 gitHead `d1df352bb709485616188ee084991c628ea8630e`；SHA-256 `4bfba8a0c823024d1926ec9d97a37a00eb60fd2adf44b3d34a686fc32e8f51e4`。Artistic-2.0，包内 LICENSE 及 bundled dependencies 自有版权/许可原样保留。仅在设备运行环境下载，不内置 APK、不复制到自有源码。

此版本使用 cacache 19，绕过当前 PRoot 与系统 npm 9/cacache 17 缓存硬链接的兼容失败；不是声称最新 npm。官方 engines 为 `^18.17.0 || >=20.5.0`，当前 Ubuntu Node 18.19.1 真机完成安装/构建验证。安装到 `/usr/local/lib/zakocoder/npm-10.9.4`，npm/npx 启动链接放 `/usr/local/bin`；保留 `/usr/bin/npm`，不覆盖用户自定义启动文件。摘要错误、下载失败或自定义启动器冲突会终止安装，不使用未经校验制品。运行环境范围见 [运行环境](docs/RUNTIME.md)。

## Ubuntu 内的 Android 构建工具

仅在用户显式安装工具包、同意 Android SDK 许可后下载到设备 Ubuntu，不内置 SDK 或额外原生二进制进 APK。安装脚本为本项目实现，没有执行上游在线安装脚本，没有复制第三方产品模块。

- Google Android SDK Command-line Tools **19.0**：`https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip`，SHA-256 `7ec965280a073311c339e571cd5de778b9975026cfcbe79f2b1cdcb1e15317ee`；对照官方 `repository2-3.xml` 的 SHA-1 `5fdcc763663eefb86a5b8879697aa6088b041e70` 核验。SDK manager 获取 Platform 36、Build Tools 36.0.0 并校验 Google 元数据。适用 Android SDK License Agreement，安装前可打开 `https://developer.android.com/studio/terms` 阅读；原包 NOTICE、各组件声明、SDK/licenses 保留，不宣称 SDK 整体属于 Apache-2.0 或可任意再分发。
- Gradle **8.13**：官方 `https://services.gradle.org/distributions/gradle-8.13-bin.zip`，SHA-256 `20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78`；Apache-2.0 与分发包中各依赖许可证原样保留。
- ARM64 原生工具由 `https://github.com/Commit451/android-arm-build-tools` 的 **platform-tools-36.0.0** release 提供，标签源码提交 `58f06a2e84ae5ed534b2f3b0cecaa281b801c51a`，下载前缀 `https://github.com/Commit451/android-arm-build-tools/releases/download/platform-tools-36.0.0/`。上游构建脚本／适配为 MIT，原始许可随 APK `assets/licenses/Android-arm-build-tools-MIT.txt` 保留；AAPT2/AIDL 等 AOSP 组件及所含依赖各遵循自己的 Apache-2.0、BSD、zlib 等许可，MIT 不替代这些上游许可。上游 release 声明基于 AOSP `platform-tools-36.0.0`，其标签中的默认 config 仍为 35.0.1，不能仅凭标签视为完整可复现输入证明。本项目未修改这些二进制，没有将其作为自编译制品或正式发行能力。
- Ubuntu JDK 17／C++ 运行库来自签名 APT 仓库，许可与源码信息保留于 guest `/usr/share/doc`；不会以本项目许可证替换。

| ARM64 文件 | SHA-256 |
| --- | --- |
| aapt2 | `7512ff7e381bea6fd310b6f6e347422c8fda21e07c6e3f0162742e95eb9d7f98` |
| aidl | `8c97356b8bba8f7aad44cfd408e3ee24c66a1258244b5d08af1c9249f50dd659` |
| zipalign | `e8856fb24b10095eb6e940c577ce96d89ddbfc45aa0f7eeaef1597ef68f11a12` |
| split-select | `fb7f0c3c87dbd4243d7e1277ba64ded2399389244058b6a4c969cc615360766c` |

## 可选 Flutter 开发工具包

用户显式安装后在设备 Ubuntu 中下载，不随 ZakoCoder APK 分发 Flutter SDK、Dart SDK、引擎、QEMU 或 guest 运行库：

- Flutter **3.47.9**：官方仓库 `https://github.com/flutter/flutter`，固定提交 `c197ca5199e9ee5661e865596c9c07294dfab51c`。安装以 Git tag 获取并核对完整 HEAD；引擎版本固定 `89c39edfdfae2949f6806e4a315c0c08522238b7`。Flutter 自有代码采用 BSD-3-Clause，下载后的原始 `LICENSE`、版权及附属组件声明保留。
- Dart SDK **3.13.7** 与匹配引擎由上述固定 Flutter SDK 的官方下载逻辑通过 HTTPS 获取；对应 Dart 源码提交由同一 Flutter 源码 `DEPS` 固定为 `416e33b0ffaef062a60ec966bb8c82ed2b83f128`，来源 `https://github.com/dart-lang/sdk`。Dart 自有代码 BSD-3-Clause，SDK／引擎各自附属库按原分发许可证保留。没有把 Flutter 或引擎整体宣称为只有一种许可；官方制品不宣称为本项目自编译。
- 独立 QEMU **9.2.1+ds-1ubuntu5.2**：Ubuntu ARM64 `qemu-user` 包，来源 `https://ports.ubuntu.com/ubuntu-ports/pool/universe/q/qemu/qemu-user_9.2.1+ds-1ubuntu5.2_arm64.deb`，SHA-256 `bb3ff9cb31b508bf6ce1b3f6bb4afe2b9a4d20a625a5d102ea3d78d753e5d4d0`。只提取未修改的静态 `qemu-x86_64` 到 Flutter SDK 的 `.zakocoder/qemu/`，不安装该发行版的系统包、不升级 Ubuntu 或替换系统 QEMU。二进制 SHA-256 为 `90458b484b67436a47c480fbfaad909cda316020dfb514e3ee40726521605d38`。
- QEMU 对应源码及 Ubuntu 补丁：`https://archive.ubuntu.com/ubuntu/pool/main/q/qemu/qemu_9.2.1+ds-1ubuntu5.2.dsc`，上游源码 `qemu_9.2.1+ds.orig.tar.xz` 的 SHA-256 为 `3d7e2940fee4ebc21ed1a39667050226aa2292f885115ebdd12c8e390071bdc5`，打包补丁 `qemu_9.2.1+ds-1ubuntu5.2.debian.tar.xz` 的 SHA-256 为 `c41a0537879a711ae0cc0224160ca33c650231a266bae68da51ed8e60868af66`，三者均在该目录。QEMU 主要采用 GPL-2.0-or-later，组件采用各自许可；包内完整 `copyright` 原样保留在二进制旁，`SOURCE.txt` 记录下载、对应源码与摘要，不将独立下载当作免除许可义务。
- `libc6-amd64-cross` 来自设备配置的 Ubuntu 签名 APT 仓库，版本随仓库更新，不宣称固定可复现；glibc 主要采用 LGPL-2.1-or-later。准确包版本、版权、例外与来源以 guest `dpkg-query`、`/usr/share/doc` 和 APT source 元数据为准。QEMU 和 cross glibc 仅供 guest 中 Android arm64 AOT 工具运行，未链接到 ZakoCoder APK；如另行分发这些包、环境镜像或修改后的组合，应同时核对对应源码、通知及再分发义务。
- 安装脚本、Android arm64 profile／release 的 `gen_snapshot` QEMU 启动包装、Dart 基础词法规则和 Flutter 应用模板为 ZakoCoder 自有实现；不修改或替换上游 x86_64 二进制，保留原始工具与许可。平台目录由用户执行 Flutter 自身的 `create` 命令生成，平台代码适用其上游声明。

安装方式、额外 Android SDK 许可、实际验收和目标限制见 [Flutter 开发](docs/FLUTTER.md)。固定框架与引擎提交不等于锁定整个 pub／APT／Maven 依赖树；安装与工程构建仍需网络。

## Maven、构建与其他依赖

精确版本统一见 `gradle/libs.versions.toml`。

- Kotlin、Coroutines、AndroidX、Compose：Apache-2.0 等各自上游声明，通过 Maven 仓库解析。
- Apache Commons Compress（Apache-2.0）：XZ/TAR 安全解包；XZ for Java：上游公开领域声明及附属许可，保留依赖内声明。
- JUnit 4（EPL-1.0）和 AndroidX Test：仅测试依赖，不作为用户项目预置数据。
- Gradle Wrapper：标准启动脚本和 jar，原始版权声明保留；仓库构建固定 Gradle 9.9.2，官方分发 `https://services.gradle.org/distributions/gradle-9.9.2-bin.zip`，SHA-256 `971fcd7150ca4ba04852c0b2ca0d2d0ab9468e14b03473eab19528809914c76b`。上文手机开发工具包的 Gradle 8.13 是独立安装版本，未随宿主构建升级。

新增或更新第三方材料需记录组件、精确版本/提交、官方来源、许可、修改、摘要和分发方式；不得删除声明。对二进制对应源码不明确的组件，不能将“未提交 Git”当作无需许可审查的理由。

## AI 网络与测试

HTTP/SSE 传输使用官方 Maven Central `com.squareup.okhttp3:okhttp:5.5.1`。Gradle 模块元数据在 Android 上选择 `com.squareup.okhttp3:okhttp-android:5.5.1`（AAR）；来源 https://github.com/square/okhttp/tree/parent-5.5.1 ，标签对应提交 `be5151ac3b63d3db405b9dbb62632c36cc6a657e`，Apache-2.0，未修改上游代码。传递依赖 `com.squareup.okio:okio-jvm:3.18.1`，来源 https://github.com/square/okio/tree/parent-3.18.1 ，Apache-2.0。APK 随附 `assets/licenses/OkHttp-Apache-2.0.txt`、`Okio-Apache-2.0.txt`，均与上述版本上游 `LICENSE.txt` 一致。测试专用 `com.squareup.okhttp3:mockwebserver:5.5.1`、`okhttp-tls:5.5.1` 仅进入 androidTest；保留上游仍发布的 `okhttp3.mockwebserver` 兼容 API，不把测试 CA、服务或配置打入生产应用。

Android AAR 的 `assets/PublicSuffixDatabase.list` 为上游生成的 Public Suffix List 数据，适用 MPL-2.0，保持原样打包。其字节与固定标签的 [Android 数据文件](https://github.com/square/okhttp/blob/parent-5.5.1/okhttp/src/androidMain/assets/PublicSuffixDatabase.list) 完全一致；对应可修改列表及上游通知位于同标签的 [public_suffix_list.dat](https://github.com/square/okhttp/blob/parent-5.5.1/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat) 和 [NOTICE](https://github.com/square/okhttp/blob/parent-5.5.1/okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/NOTICE)。APK 保留通知 `assets/licenses/OkHttp-PublicSuffix-NOTICE.txt`，并随附完整 `OkHttp-PublicSuffix-MPL-2.0.txt`（来源 https://www.mozilla.org/MPL/2.0/ ）。制品中的其他声明保留。

| Maven 制品 / 上游数据 | SHA-256 |
| --- | --- |
| okhttp-android:5.5.1 的 okhttp.aar | `ce00fd7751cf7e4f28ba73a0287b3cc0c62b8b83f038e428592eeef189513ee1` |
| okio-jvm-3.18.1.jar | `b97b640557a650d15411f2be29aef558c4e422a83653cb18ba494311dbed18be` |
| AAR 内 assets/PublicSuffixDatabase.list | `c75ab827afd7ffff59a51b14729c25dbfc3b45237eb40ccf02bec7b7d44304a4` |
| 固定标签中的 public_suffix_list.dat | `986879fc41f0a5cc65f5e7d88fa68f6f0d9c366bb620418b8b8045f61a134077` |

Chat Completions 请求、SSE delta 和工具关联按公开协议独立实现，未复制 Operit 业务代码，未引入其 Agent、脚本引擎或插件模块。协议参考 OpenAI 官方 SDK schema： https://github.com/openai/openai-python/blob/main/src/openai/types/chat/chat_completion_chunk.py 。本项目没有嵌入该 SDK 源码或运行依赖。

## Markdown

CommonMark Java `org.commonmark:commonmark:0.33.0` 与 `commonmark-ext-gfm-tables:0.33.0`，官方来源 https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.33.0 ，标签提交 `9449f074e418c26c4a4473c27c874b4d025f3742`，未修改上游。BSD-2-Clause，原有源码版权及许可 `assets/licenses/CommonMark-BSD-2-Clause.txt` 保留；0.33.0 两个 Maven JAR 的 `META-INF/LICENSE.txt` 声明 Atlassian Pty Ltd，原文另附 `assets/licenses/CommonMark-Maven-BSD-2-Clause.txt`，不以旧声明替换制品通知。Maven JAR 上游声明保留。只解析 AST，Compose 渲染由本项目实现，不引入 WebView 或网络图片加载。

| Markdown 制品 | SHA-256 |
| --- | --- |
| commonmark-0.33.0.jar | `9f92ba931b9318d091f3491291858eb61b518b0b554cb79520cf645d55c3b533` |
| commonmark-ext-gfm-tables-0.33.0.jar | `0c7d4dd4a65e76526f5ab6f8a5ad5c6148f8bd4d9b48b021ea4529088070cb19` |

## 内置手机 Skill 指令

APK `assets/skills/` 的 48 个中文指令文件是 ZakoCoder 自有实现，指令包版本 `1.1.0-zakocoder`（保留既有文件版本），按本项目 Apache-2.0 许可提供。它们按用户选定的任务用途重新编写，不分发电脑端同名 Skill 原文、第三方参考 checklist、脚本、hook 或插件。未引入新第三方代码、库或云服务。参考材料标识、精确 SHA-256 及实际 APK 输入摘要见 [来源清单](docs/builtin-skills-provenance.json)，行为及权限边界见 [AI 任务工作流](docs/AI_WORKFLOW.md)。同名表示用途，不宣称是上游官方手机版或完整移植。

## 可选 ARM64 Android NDK

手机 Ubuntu 内可选下载 HomuHomu833/android-ndk-custom 的 GNU/Linux ARM64 r28c 制品，不打入 APK：

- 仓库：<https://github.com/HomuHomu833/android-ndk-custom>；发布标签 `r28`，当前标签指向 `3bd061d0fa8b0eb37845503b840045fdab757bf2`。标签与发布资产可被上游更新，因此安装以固定摘要为准，不声称该标签可复现对应资产。
- 文件：<https://github.com/HomuHomu833/android-ndk-custom/releases/download/r28/android-ndk-r28c-aarch64-linux-gnu.tar.xz>，127,882,848 字节；SHA-256 `3e961b2dac764b0e326b271307e7059c2ef1ce3dac5223e75302400727cc046b`。
- `source.properties` 声明 NDK `28.2.13676358`。制品中的 Clang 19 自述源自 HomuHomu833/llvm-custom 提交 `dbdd29d3ef3c16cda5c80bc6655f2f8f7f076c8a`；这是社区修改工具链，不是 Google 官方 ARM64 Linux NDK，也不是本项目自编译产物。
- 上游封装工程 MIT 声明保留在 `app/src/main/assets/licenses/Android-ndk-custom-MIT.txt`。该 MIT 不替代 NDK、LLVM、libc++、sysroot 等组件自身的许可证；下载目录中的 `NOTICE`、LLVM `NOTICE` 和其他声明随制品完整保留。APT 提供的 CMake、Ninja、Python 和运行库使用 Ubuntu 包自身的版权材料。
- 上游包含 ARM64 host 识别及兼容目录链接，项目未复制其产品代码。当前验收范围为 Ubuntu ARM64 中的 CMake/JNI Debug 构建；不据此宣称任意 NDK 项目或 `ndk-build` 已验证。Release 分发材料与设备覆盖审查仍然有效。

## 图片方向元数据

图片导入使用 Google Maven 的 `androidx.exifinterface:exifinterface:1.4.2` 读取 EXIF 方向，随后由本项目重新编码 JPEG，不保留来源元数据。官方来源 https://developer.android.com/jetpack/androidx/releases/exifinterface#1.4.2 ，源码对应同版本 Google Maven sources JAR；未修改上游代码，Apache-2.0。AAR SHA-256：`6bb2b68682a2023c55f35f941444ffea0157947b061e4fd7606ba935e2e77425`。通过 Gradle 解析并随 APK 分发；AndroidX 原有许可适用，不替换版权声明。

## SSH 客户端

SSH 能力包使用 Maven Central `com.github.mwiede:jsch:2.28.8`，官方来源 https://github.com/mwiede/jsch ，固定标签 `jsch-2.28.8`。原始 BSD 许可证保存在 APK `assets/licenses/JSch-BSD.txt`；未修改或复制上游实现。通过原生 Java SSH 协议连接，不依赖 Operit、QuickJS、宿主 Shell 或 Ubuntu SSH 客户端。主机指纹与认证凭据由原生配置界面管理，库的原始异常不会进入模型工具结果。

## Miuix

Miuix UI / Preference 0.9.4 (`top.yukonga.miuix.kmp:miuix-ui`, `top.yukonga.miuix.kmp:miuix-preference`), upstream https://github.com/compose-miuix-ui/miuix/tree/v0.9.4 , commit `39c40f99844227b853f0049a0933b1f3ae6c00ba`. Copyright 2025, compose-miuix-ui contributors. Apache-2.0. Includes its same-version miuix-core and miuix-squircle modules. Unmodified Maven Central artifacts; original license is bundled as `assets/licenses/Miuix-Apache-2.0.txt`. Used for native theme, controls, grouped setting preferences, menus and progress indicators.


## 侧栏快捷图标

Lucide 0.468.0，来源 https://github.com/lucide-icons/lucide/tree/0.468.0/icons 。使用 book-open-check、plug、blocks、container、square-terminal、settings-2，SVG 转换为 Android VectorDrawable，路径几何保持原意；无运行时网络或新增库依赖。ISC 许可证及上游版权声明保存在 `app/src/main/assets/licenses/Lucide-ISC.txt`。

## 品牌图片

应用全彩图标、透明项目 Logo 与 README 角色插画由维护者提供。分发文件使用固定路径 `app/src/main/res/drawable-nodpi/ic_launcher_art.webp` 和 `docs/assets/brand/`，经过尺寸适配及无损 WebP 编码，透明插画保留透明通道。未加入其余宣传画报。系统单色主题与通知使用本项目绘制的简化鱼形编码标记。

## Android 设备 Root 与服务

使用 `com.github.topjohnwu.libsu:core:6.0.0` 与 `com.github.topjohnwu.libsu:service:6.0.0`，官方源码 https://github.com/topjohnwu/libsu/tree/6.0.0 (commit `8c3e80ffe466b89ff875471e542d77e6a1b480c5`) ，Apache-2.0。未修改上游库。完整许可证随 APK 的 `assets/licenses/Libsu-Apache-2.0.txt` 提供；源码头版权归 John “topjohnwu” Wu 及原贡献者所有。依赖仅承接设备已授予的 Root，不提供 Root 获取或绕过系统授权的能力。

## 可选 Codex CLI 终端工具

仅在用户确认安装工具包后，于 Ubuntu 中下载 OpenAI Codex CLI **0.172.0** 完整 standalone 包，不随 APK 分发、不复制上游实现。官方源码及版本：`https://github.com/openai/codex/tree/rust-v0.172.0`，Codex 自有代码 Apache-2.0；保留完整包内原始许可证、版权和各附属组件声明，附属组件仍适用各自许可证。安装脚本为 ZakoCoder 自有实现，不执行远程在线安装脚本。

固定来源 `https://github.com/openai/codex/releases/download/rust-v0.172.0/`：

| 完整包 | 大小（字节） | SHA-256 |
| --- | --- | --- |
| `codex-package-aarch64-unknown-linux-musl.tar.gz` | 201917755 | `faf17b8071927f33346a805dc8cb45de4e08c0d75cf0e5e68cecddca28b8861e` |
| `codex-package-x86_64-unknown-linux-musl.tar.gz` | 200434347 | `63e3b00065ed7f62166d0522e17f663cb866a31d80d03e63365482ed34a1d991` |

摘要对应官方 Release 资产元数据与 `codex-package_SHA256SUMS`；安装保留 `bin/`、`codex-path/`、`codex-resources/`、包清单及其余归档内容，不裁剪为单二进制。使用方式和 PRoot 沙箱限制见[运行环境](docs/RUNTIME.md#codex-cli-终端工具)。
