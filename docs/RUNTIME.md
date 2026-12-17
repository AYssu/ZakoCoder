# 运行环境与终端

默认构建 Lite ARM64 调试版；Lite／Full 均可选择 ARM64 或 x86_64，Debug 与 Release 的分发矩阵各为四个 APK。x86_64 提供对应原生库、Ubuntu 和基础终端，用于 Android 模拟器及系统兼容性验证。x86_64 不包含托管 Android SDK／NDK 工具包，测试范围和执行记录见[兼容性说明](ANDROID_COMPATIBILITY.md)。运行环境采用 Ubuntu 用户空间与 PRoot，不需要 QuickJS；它是开发工具兼容层，不是安全沙箱。

## 安装与发行限制

Lite 的 Ubuntu 可在线下载或从维护入口手动导入固定离线包。Full 在主 APK 内包含对应 ABI 的固定 Ubuntu 包，初始化时无需下载基础镜像。两版都使用外部 HTTP／SOCKS5 代理，不包含代理内核或插件；Full 不包含所有开发工具包或模型服务。

Full 首次进入且未存在任何 rootfs 时，在应用数据加载、页面可见后启动本地初始化；下载代理不可用不影响内置环境包解压。复制、摘要校验、解包和 Bash 自检在 IO 调度器执行，前台进度及取消入口可见，安装期间使用现有开发前台服务。失败或取消不标记已安装，可在环境页重试；进程被终止后重新进入应用可重新初始化，不能承诺系统杀进程后继续执行。缺失或损坏的内置包明确报错，不静默转为联网下载或切换 ABI。

Lite／Full 保持相同包名、环境及项目位置；签名一致且版本满足系统覆盖安装规则时可相互切换，已有环境不会被自动初始化覆盖。即使旧环境标记不兼容或目录不完整，也不自动删除或重装。环境初始化互斥执行；临时归档和解包暂存不作为就绪环境，取消清理自身暂存，不清理项目。


`runtime/artifacts.json` 固定自编译原生制品提交及 Ubuntu 镜像版本、大小、SHA-256 与解包前缀。本地 Gradle 构建默认校验并使用 `native-runtime/prebuilt/<ABI>/` 的 PRoot／loader，复制到忽略目录 `runtime-artifacts/`，不调用 Python 或原生编译工具。显式重建、缺失产物或 CI 源码验收通过 `scripts/prepare_runtime.py` 调用独立 `native-runtime/` 子项目，从仓库内固定源码构建并校验产物锁与 ELF；不下载第三方预编译 PRoot，不依赖本地参考源码。

PRoot／loader 已使用固定 NDK 自编译，完整输入与测试见[独立子项目](../native-runtime/README.md)。Release 打包仍等待维护者审查分发材料和设备覆盖；准确来源和许可见[第三方说明](../THIRD_PARTY.md)。

应用按实际安装的原生库 ABI 选择固定 Ubuntu noble ARM64 或 x86_64 基础系统：Lite 显式下载，Full 优先复制 APK 内置包；两者都可通过 SAF 导入该架构摘要相同的离线包，不接受任意 rootfs。ARM64 的既有清单、根目录及安装标记保持不变；不能将已有 ARM64 根目录直接切换为 x86_64，错误架构离线包不能通过校验。安装依次完成来源复制或下载／校验、暂存解包、guest Bash 自检及就绪标记；失败或取消清理暂存，不能显示已安装。进程中断后下次安装清理遗留暂存，重新执行事务，不续接未完成的解包。至少需要 600 MiB 可用空间；基础镜像约 60 MiB 下载、280 MiB 解包，额外工具另占空间。

未带有效就绪标记的旧环境目录允许重试安装：先在应用私有目录内重命名为带随机标识的 `.incomplete-*` 保留副本，再建立新环境。移动失败会停止，替换安装失败也不删除保留副本；它会继续占用空间，不属于自动缓存清理。已完整安装的环境不能被这一流程覆盖。

解包限制路径、条目数和大小，拒绝越界链接与异常条目；合法 guest 绝对链接转换为内部相对链接。设备节点不从归档恢复，运行时显式绑定。PRoot 从 APK 提取的 nativeLibraryDir 执行，不直接执行可写目录内下载的宿主二进制。

## 工作目录与进程

私有项目路径为 `files/workspaces/<uuid>`，guest cwd 为 `/workspace/<uuid>`。SAF 只负责副本导入导出，不将 URI 转成猜测的宿主路径。导入限制 20,000 条目、512 MiB、40 层，跳过依赖缓存、生成目录、`.git` 和符号链接；导出新建目录，单文件上限 512 MiB、总计上限 2 GiB，并按实际复制的字节检查增长；不保证完整备份或原始 POSIX 元数据。

所有命令具备明确环境、项目、cwd 和 argv。普通命令由固定宿主 wrapper 报告 PID，待记录同 UID 进程的启动身份后再执行 PRoot，脚本作为 guest Bash 参数传入；模型文本不拼接到宿主命令。取消只终止归属可验证的进程树，清理前复核 PID 与启动时间，避免误停复用 PID 的其他进程；不按全局进程名清理。

项目共享应用权限、Ubuntu 用户空间及映射目录。获批 Shell 命令可以访问其他挂载项目，结构化文件工具的路径保护不能当作整个运行环境的隔离保证。

在设置的权限管理中授予本地文件访问后，新建的 Ubuntu 命令和终端会将当前 Android 用户的主共享存储绑定到 `/sdcard`、`/storage/self/primary` 及其实际路径（主用户通常为 `/storage/emulated/0`）。三个入口访问同一份手机原文件，不复制到工作区，不需要 Root。未授权或目录不可读时不添加绑定；授权变化后需新建终端，已有会话不自动重建。应用不代替用户授权，也不开放其他应用的私有数据或绕过 `Android/data` 等系统限制。

AI 会收到当前挂载状态和可用路径，通过已获批的命令访问用户指定文件；结构化文件读写、项目文件树和检查点继续以工作区为范围。共享目录之外的系统路径不会因此开放，工作区外修改也不能由任务检查点恢复。共享存储不完整支持 Linux 执行权限与符号链接，构建仍建议使用 Work 私有工作区。

## 工具包与项目依赖

| 工具包 | 安装范围 |
| --- | --- |
| 基础／Git | Bash、Git、CA、curl |
| Codex CLI | 可选官方 0.172.0 完整包，ARM64／x86_64；按需下载约 200 MB，需至少 1 GiB 可用空间，无需 Node.js／npm |
| Node.js | nodejs、npm；当前保留系统 npm 并使用固定 npm 10.9.4 处理兼容性 |
| Python | python3、pip、venv |
| Go／Rust | golang-go／rustc、cargo |
| JVM | OpenJDK 17 headless |
| C/C++ | build-essential、cmake、pkg-config |
| 交互 Shell | 可选 Zsh，默认 Bash |
| Android | JDK 17、SDK Platform 36、Build Tools 36.0.0、Gradle 8.13 与 Linux ARM64 AAPT2／AIDL／zipalign／split-select；用户确认 SDK 许可后安装 |
| Android NDK | 可选社区 GNU/Linux ARM64 NDK r28c、APT CMake、Ninja、Python；要求 Android 工具包已安装或同批安装 |
| Flutter | 可选固定 Flutter 3.47.9／Dart 3.13.7，官方框架与引擎；ARM64，额外至少 8 GiB 可用空间；Android APK 另需 Android 工具包，见 [Flutter 开发](FLUTTER.md) |

工具包独立于项目存在；类型识别只推荐，不隐式勾选或安装。包名来自固定白名单，多选后展示去重安装清单，确认后执行 APT；保留签名验证，不跳过校验。探针真实执行版本命令，分别表示缺失、失败及就绪。运行配置和安装改变后刷新，手动修改环境后可主动重检。发行版版本未必满足项目要求，当前无任意包市场、卸载或通用版本管理。

项目识别为有界扫描，不执行清单。依赖计划检查根清单，支持 npm ci/install、独立 `.venv` 与 pip、go mod download、cargo fetch、Gradle wrapper dependencies；在没有 Ubuntu 时也可识别计划，执行仍要求环境就绪并确认 cwd 和脚本。项目或依赖安装脚本可能有副作用，不能当作纯下载。嵌套工程、Maven 和 C/C++ 系统依赖需明确手动处理。

PRoot 硬链接模拟使用持久 `rootfs/.zakocoder-links`，统一将规范化路径传入 `PROOT_L2S_DIR`；新 PTY 和命令共用准备逻辑。该目录不随下载缓存清理，不自动修复历史断链，也不提供额外隔离。

## Codex CLI 终端工具

在「环境 → 工具包 → Codex CLI」选择安装并确认后，应用在 Ubuntu 内安装下载依赖，再从 OpenAI 官方 GitHub Release 获取 `rust-v0.172.0` 的 `codex-package-<target>.tar.gz` 完整包。下载支持有界重试与断点续传，固定大小和 SHA-256 校验成功后才解压；不是只复制 `codex` 单文件，也不增加 APK 内置二进制。

保留官方布局：`/root/.codex/packages/standalone/releases/0.172.0-<target>`，`current` 指向该目录，`/root/.local/bin/codex` 和 `codex-code-mode-host` 指向对应启动文件。旧启动文件保留唯一命名备份；已有损坏或未知的固定版本目录不会自动删除，需用户移走后重试。完整归档缓存在 `/root/.cache/zakocoder/codex`，下载中断保留部分文件；取消不会回滚已安装的 APT 包。后续通过 Codex 自身更新到的完整安装可继续被检测识别。

新终端及项目命令的 PATH 包含 `/root/.local/bin`；安装前已打开的终端需要重新创建。在终端执行 `codex --version`、`codex doctor` 检查，再运行 `codex login` 登录或自行在 Ubuntu 中配置兼容服务，最后运行 `codex`。应用管理的 Bash/Zsh 交互终端中，官方工具包的 `codex`、`codex resume` 和 `codex fork` 默认使用 `--no-daemon`，避免依赖 `ps` 和常驻服务；不修改沙箱或审批策略。安装器不读取、导入或改写 Codex 账号凭据及 `config.toml`，也不将 ZakoCoder 的模型配置传入 Codex。

本功能仅提供终端工具安装与完整性／版本探测，不接管应用对话。探测就绪不代表已登录、模型可用或沙箱可运行；未配置账号/API 时由 Codex 提示。PRoot 不提供系统级安全隔离，其环境可能无法使用 Codex 的 bubblewrap 沙箱。应用不会自动设置无沙箱参数或改写审批策略；若出现相关错误，用户需根据 Codex 提示明确决定运行策略。来源、许可及固定摘要见[第三方说明](../THIRD_PARTY.md)。

## Flutter 开发环境

Flutter 是独立可选工具包，安装到 guest `/opt/zakocoder/flutter`；需先安装 Ubuntu，并预留至少 8 GiB 可用空间。安装固定官方 tag，核对 Git HEAD 与引擎版本，下载官方 Dart／引擎制品，安装成功后才标记就绪。安装和 APT 操作需要用户确认；首次下载及后续项目依赖会访问 GitHub、Flutter 存储、pub 和 Maven 等上游。新终端与项目命令获得工具路径，已打开的终端需要重新创建。

手机 ARM64 运行官方 ARM64 Dart；Android arm64 profile／release AOT 中仍需运行的 x86_64 `gen_snapshot` 由受限包装器调用独立固定 QEMU 9.2.1 与 Ubuntu APT `libc6-amd64-cross`。包装只覆盖这两个目标，不代表整个 x86_64 SDK、其他 ABI 或任意 Linux 工具均可执行。独立 QEMU 不升级或替换系统包。Android SDK 与 NDK 需要另行安装，SDK 许可需明确确认；其他插件需要的 CMake 或特定工具版本也需另行准备。详细操作、来源和实际验证状态见 [Flutter 开发](FLUTTER.md) 与 [第三方说明](../THIRD_PARTY.md)。

## Android Debug 构建

以下托管 Android SDK／NDK 工具包仅支持 ARM64。x86_64 会在执行安装和 APT 变更前明确拒绝这些包，已有 ARM64 标记也不会向 x86_64 进程注入对应 PATH／JAVA_HOME；基础 Ubuntu、Shell 和通用 APT 工具不受此限制。

环境工具包中的 Android 需要先装 Ubuntu、至少 3 GiB 可用空间，并显式同意 Android SDK 许可。APT 安装 JDK 17、curl、CA、unzip 及运行库；之后在 guest 安装 SDK Command-line Tools 19.0、Platform 36、Build Tools 36.0.0 与 Gradle 8.13。四项需要执行的原生构建工具使用固定摘要的 Linux ARM64 制品。Google SDK 包由 sdkmanager 校验其发布元数据；CLI、Gradle、ARM64 制品另核对固定 SHA-256。版本、来源和许可见[第三方说明](../THIRD_PARTY.md)。

完整工具链验证通过后才写入 `/opt/zakocoder/android/.ready`，失败不会标记就绪。取消后 APT 副作用不会回滚；下一次安装取得独占锁后清理遗留暂存（强制结束时 shell 的退出清理不一定执行）。损坏的本版本托管工具链会在新安装验证通过后换入，旧目录保留为 `.android-backup.*`；不会替换未知版本或用户自建目录。已校验的固定下载缓存和断点位于 guest `/var/cache/zakocoder-android`，占用计入已用空间，不属于环境页的镜像下载缓存。不要手工删除共享 Gradle 缓存或签名来排查构建问题。

后续新终端和项目命令注入 ANDROID_HOME、JDK 17、Gradle PATH、AAPT2 路径覆盖。适配仅在托管工具链就绪时生效，不写项目 `local.properties`，不覆盖用户 Gradle 配置或启动文件；安装前已打开的终端需重新创建。HTTP／SOCKS 设置同时传递给 SDK manager 和 Gradle 的 Java 网络层；Google／Maven／GitHub 不可达时需要先配置可用网络或代理，软件不擅自更换依赖仓库。

SDK manager 和 guest Gradle JVM 不继承 Android 应用的 SOCKS5 认证器，目前只支持 HTTP 或无认证 SOCKS5 代理。选择需账号密码的 SOCKS5 时，Android SDK 安装会在下载及 APT 变更前明确拒绝；已有 SDK 的 Gradle 联网构建也需先改用受支持的代理。该限制不禁止普通终端及支持认证 SOCKS5 的 guest 工具运行。

新建项目可选 Android Java 或 Kotlin：系统 Activity + TextView，固定 AGP 8.13.2、Kotlin 2.2.21（Kotlin 模板）、compileSdk 36、Build Tools 36.0.0。终端执行 `gradle --no-daemon :app:assembleDebug`；项目构建命令配置会预填相同脚本，仍需用户保存并确认执行。模板不携带 Gradle Wrapper 二进制；导入已有项目优先使用其 Wrapper，但其 JDK、插件、SDK 版本与额外原生工具需要另行适配。不能由本阶段推断任意 Android／Compose／NDK 工程都已兼容。

构建产物通常位于 `app/build/outputs/apk/debug/app-debug.apk`。从项目文件页打开 APK，先确认文件；未知来源权限交给系统设置，授权返回后需重新打开文件。应用在 IO 线程将 APK 复制到独立缓存，通过仅暴露 `cache/apk-install/` 的 FileProvider 给系统安装器只读授权，不开放整个项目，不静默安装、卸载或覆盖用户数据。缓存单 APK 上限 512 MiB、总计 1 GiB，保留近期副本供安装器读取，超过 24 小时的副本在下次准备时清理。系统负责最终格式、签名、设备兼容检查和用户安装确认。

### 可选 NDK / JNI 构建

Android NDK 是独立可选工具包，需要 Android 工具包就绪、额外至少 3 GiB 可用空间。安装固定摘要的社区 GNU/Linux ARM64 NDK r28c（28.2.13676358）到 `/opt/zakocoder/android-ndk-r28c`，保留制品许可证；不是直接运行 Google 的 x86_64 Linux 编译器。来源和限制见[第三方说明](../THIRD_PARTY.md)。APT 安装 CMake、Ninja、Python 与解压依赖。

安装与 SDK 共用独占锁，完整解包并实际运行 Clang、LLD、CMake、Ninja 后才标记就绪。NDK 注册到托管 SDK 的 `ndk/28.2.13676358`，不覆盖已有用户目录或不同目标的链接；已损坏的本版本托管安装在替换前保留备份。固定下载缓存与 SDK 共用目录，取消不会回滚 APT 包。SDK 修复后若注册丢失，重新安装 NDK 工具包可恢复注册。

新终端和项目命令注入 NDK 路径与 ANDROID_NDK_HOME/ROOT。新建“Android Kotlin + C++”项目，运行相同的 `gradle --no-daemon :app:assembleDebug`；模板固定 NDK r28c、CMake 3.28.3，仅构建 arm64-v8a，以静态 libc++ 链接 JNI 库。CMake 从 Ubuntu PATH 查找匹配版本，避免下载 x86_64 的 SDK CMake。已有工程需自行匹配 ndkVersion、CMake 版本及 ABI；不会改写用户项目配置。

其他 NDK 版本／ABI／复杂第三方库、模拟器和正式签名发行不在本阶段验收范围。

### 在手机上构建 ZakoCoder 自身（历史验证）

在切换独立自编译运行时前，曾在 Android 13 ARM64 真机的应用 PRoot 内，使用上述 Android 和 NDK 工具包完成当时 ZakoCoder 源码的 `:app:assembleDebug`，覆盖 Compose 页面和终端 `ndk-build` JNI 库。首次完整构建（包含依赖下载）耗时约 8 分钟，生成 APK 的签名验证通过；本次未用该包覆盖安装现有应用，不代表任意 Compose 工程都已兼容。

当前 `native-runtime/` 固定的运行时构建宿主为 Linux x86_64，手机 ARM64 社区 NDK 尚未适配该配方与产物锁，不能把以下历史命令当作当前仓库手机自构建已通过。历史验证命令为：

```sh
python3 scripts/check_repository.py
gradle --no-daemon :app:assembleDebug --max-workers=2 \
  '-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8' \
  -Pkotlin.compiler.execution.strategy=in-process --console=plain
```

这里使用工具包内与 Wrapper 相同版本的 Gradle 8.13，限制并行和堆大小以降低手机内存压力；仍需要足够可用内存、存储及可访问依赖仓库的网络。本次使用临时 HTTP 代理访问 Google、Maven、GitHub，直连网络未验收。当时构建会下载固定 PRoot 验证制品；当前版本改为源码编译，新的宿主限制见上文。

Debug 签名由构建环境生成，手机内生成的签名可能不同于现有安装包或 CI 包。签名不同不能直接覆盖安装；不要为测试自构建而卸载承载项目和会话的应用。

## 交互终端与预览

从助手、侧栏、工作区或环境进入终端时直接打开已有会话；当前工作区没有会话且环境就绪时自动新建，不再经过卡片列表。环境未安装或未选工作区时显示相应提示。终端无顶部标题栏，顶部显示系统时间、电量等状态信息并保留黑色安全留白；底部系统导航区保持可见并使用黑色背景，避免首次返回只唤出系统栏，固定黑色沉浸画布、JetBrains Mono Bold 字体，默认 9sp，已保存的字号保持不变，可从设置调整。两排辅助键提供 Esc、Tab、Home、End、方向键、Ctrl／Alt、/、键盘、更多和会话切换。两排按键提供可见按压与轻触反馈，方向键支持长按连续移动，松手或取消立即停止；隐藏键盘保留终端焦点，切换会话先恢复焦点再重接输入法，辅助键不抢走键盘输入。返回恢复实际来源页面及系统栏，保留会话；关闭会话仍需单独确认。

终端复用 Termux Apache-2.0 基础库和本仓库编译的 PTY JNI，最多四个会话、每会话 4,000 行滚动缓冲。输入法直接连接 TerminalView，辅助键使用同一编码路径。新建、切换、重组与主题变化不重启已有 PTY。

Bash 与 Zsh 的应用托管启动配置默认提供 `ls --color=auto` 别名：直接在终端列目录时显示颜色，管道与文件重定向保持纯文本。只对新交互终端生效；安装器、探针和 AI 非交互脚本不加载该配置。Bash 使用明确的托管 rcfile，不自动加载用户启动文件；Zsh 仍在默认配置后加载已有用户 `.zshrc`。

Bash／Zsh 偏好只影响新终端，安装及探针脚本固定使用 Bash。应用管理的 ZDOTDIR 提供启动配置，加载已有 `/root/.zshrc`，不覆盖该文件；自定义提示符优先。托管 `.zshenv` 禁止 Ubuntu 系统配置提前重复执行 compinit；默认 Zsh 先使用内置文件／命令补全，在后台准备完整补全缓存，缓存就绪后在下一次提示符边界接入并重新检查目录权限；首次 Tab 不再同步扫描补全目录。缓存准备失败时保留基础补全，不阻塞输入；已有非空用户 `.zshrc` 时保留启动时初始化，兼容其 compdef 配置。默认提示符使用简短的 `zako@ubuntu`，不显示长项目名；实际工作目录仍绑定所选工作区。已有终端不会被注入提示符修改命令，新配置从新会话生效。

AI 可按项目权限列出、读取、新建、输入、中断及关闭终端，与手动会话共享名额。任务结束不自动关闭服务；Ctrl+C 中断前台程序，关闭会话或停止全部终止归属进程。返回原页面和 Activity 重建保留会话，应用进程被回收后不保证继续运行或恢复滚动历史。

网页服务应在可见终端前台运行，例如 `python3 -m http.server 8000 --bind 127.0.0.1`。应用可将本机 HTTP(S) 地址交给系统浏览器；自动候选仅含主机和端口，子路径需手填。默认回环访问不等于局域网开放，候选地址不证明服务可用。

## SSH 客户端

在「环境 → 工具包」选择「SSH 客户端」，安装 Ubuntu 的 `openssh-client`。工具检测分别核对 `ssh`、`sftp`；已具备客户端时显示实际状态，无需重复安装。此包支持 ARM64 与 x86_64，不会安装或启动手机上的 SSH 服务端。

在工作区终端连接自己的服务器：

```sh
ssh user@host
# 自定义端口
ssh -p 2222 user@host
sftp -P 2222 user@host
```

主机、端口和用户名换成实际值，首次连接核对主机指纹，密码在终端输入；密钥和 known_hosts 由 Ubuntu OpenSSH 管理。AI 也可通过普通命令或可见终端调用客户端，沿用命令审批，不再有单独的 SSH 配置页或 `ssh_remote` 工具。旧原生 SSH 配置不会自动转成命令或导出凭据，需要重新配置客户端。

远程命令使用远端用户身份，不受本地工作区检查点恢复；停止本地命令也不保证终止远端后台进程。工具包安装与检测不证明某台服务器可连接，认证与网络仍需按实际目标核对。

## 设置、恢复与兼容

未配置用户默认使用清华 Ubuntu 软件源（ARM64 使用 `ubuntu-ports`，x86_64 使用 `ubuntu` archive）与 `223.5.5.5,119.29.29.29` DNS；已有保存选项保持不变。软件源、IPv4 DNS 写入 guest 配置；附加 PATH 及 HTTP／SOCKS5 代理用于新进程。代理接受 `http://host:port` 与 `socks5://[user:password@]host:port`（HTTP 不支持凭据，SOCKS5 凭据可省略），作用于环境镜像下载与 AI 请求。SOCKS5 凭据通过 Android Keystore 加密保存在本机、界面以打码形式显示、不写入日志；应用请求（HttpURLConnection／OkHttp 经 `java.net.Proxy.Type.SOCKS`）经 JDK SOCKS 认证层使用该凭据，并实测把目标域名发送给代理（SOCKS5 ATYP=3）、由代理侧解析；guest 进程在 HTTP 下导出 `http_proxy`／`https_proxy` 等变量，SOCKS5 下只导出 `socks5://` 形式的 `ALL_PROXY`（**配置认证时该变量包含凭据，对 guest 进程可见**），guest 工具是否在本机解析域名取决于工具（curl／git 对 `socks5://` 本机解析，仅 `socks5h://` 才由代理解析，本项目不导出 socks5h）；apt 等只识别 HTTP 代理的工具不会走 SOCKS5。缓存清理仅删除环境下载缓存，不删除项目、已装工具或持久硬链接目录。

取消 APT 可能留下 dpkg 未配置状态，需确认后执行 `dpkg --configure -a` 并重检；取消不等于回滚已安装包。暂不提供自动环境升级、重装迁移或任意 rootfs 管理。

网络代理在「设置 → 网络代理」配置，仅连接用户提供的 HTTP／SOCKS5 服务。应用不再安装或启动代理内核，也不导入机场订阅或管理节点。外部代理可以运行在同一台手机或可访问的其他设备上；网络范围、认证及实际转发结果取决于该服务。配置与使用边界见[网络代理](PROXY.md)。

前台服务提供运行通知和停止入口，但不能保证系统永不回收。最低 Android 版本、新系统前台服务行为、不同厂商与工具链仍需设备覆盖。发布门槛见[发布流程](RELEASING.md)，进程与权限实现约束见[架构](ARCHITECTURE.md)。

## 绑定本地项目

项目库的“绑定本地目录”使用图形化文件夹浏览器，逐级进入包含源码的目录并点击“使用此文件夹”，无需手工输入路径，不复制文件。目录枚举在 IO 调度器进行，符号链接不作为可浏览项目。编辑器、AI 文件工具和项目进程解析同一个根；PRoot 中仍以稳定 UUID 挂载在 `/workspace/<uuid>`，目录名含空格和中文无需手动转义。禁止系统目录、其他应用私有目录、符号链接、重叠绑定及含 PRoot 绑定分隔符的路径。

Android 11 及以上通过系统设置单独申请“管理所有文件”访问（不是只授权所选文件夹）；Android 8–10 使用存储权限。拒绝授权不影响既有私有项目。该权限不是 AI 审批，也不提供 root 或云盘访问能力；Google Play 分发还需独立符合相应政策。

共享存储通常不支持完整 POSIX 权限、符号链接或直接执行文件；npm、Git、原生构建等工程可能受限。应用不会把绑定失败静默改成导入。需要完整 Linux 文件语义时使用应用私有工作区。移除绑定项目保留原文件，私有会话、草稿等仍按项目生命周期管理。

图形化选择不把 SAF URI 推断成 Linux 路径；只提供文档 URI 的来源仍应导入副本。

## 工作区依赖缓存

「环境 → 独立依赖缓存」默认关闭，按当前工作区保存。开启后，新终端和该项目的新 Ubuntu 命令会获得独立的 npm、pip、Gradle 用户目录、Go 模块和构建缓存、Dart Pub 缓存。Gradle 用户目录中的全局配置也会随目录切换；原有终端继续使用原环境。工具明确设置的路径可能优先。缓存可能增加下载量和占用，关闭不会删除内容，移除工作区才清理应用管理的独立目录。

Ubuntu、系统包、工具链版本与 Git 登录仍共享；项目 `.venv`、`node_modules`、源码与锁文件仍按项目维护。此选项不提供跨项目权限隔离，也不会执行仓库里的启动脚本。
