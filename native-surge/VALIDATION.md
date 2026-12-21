# Surge JNI 验证记录

2026-12-21 在 Windows 11 Pro 10.0.26300 x64、AMD Ryzen 7 9800X3D（8 核 16 线程）、约 64 GiB 内存、GraalVM JDK 21.0.12+7.1、MSVC 19.51.36260 上测试。Surge XT 1.4.1 源码版本为 `766243b35c4791c0484bf3adade0fed8dc45359d`。Release 使用静态 CRT 和 PUC Lua 5.2.4。独立构建的 DLL 为 7,505,920 字节，dumpbin /dependents 列出 KERNEL32.dll。

## 复现

在 mod 目录使用 PowerShell，JAVA_HOME 指向 JDK 21。先执行 `python tools/prepare_surge.py` 初始化 vendor/surge 和所需子模块。首次配置时 CMake 会用 Git 拉取固定版本的 dr_libs，通过 dr_flac 解码工厂 IR。下面的命令用 Gradle 打包的资源执行独立 Java 程序。性能测试关闭 JNI 检查，固定 128 MiB Java 堆。

~~~powershell
.\gradlew.bat bundleSurge
$testDir = 'build/native-surge-dev'
$audio = 'src/main/java/com/dfdyz/dpiano/client/audio'
New-Item -ItemType Directory -Force $testDir
Expand-Archive build/surge-bundle/bundle.zip -DestinationPath $testDir -Force
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -d $testDir "$audio/PianoSynth.java" "$audio/SurgeSynth.java" "$audio/SurgeParameter.java" native-surge/SurgeValidation.java
& "$env:JAVA_HOME/bin/java.exe" -ea -Xcheck:jni -cp $testDir SurgeValidation "$testDir/surge_jni.dll" "$testDir/data" bridge
& "$env:JAVA_HOME/bin/java.exe" -ea -Xcheck:jni -cp $testDir SurgeValidation "$testDir/surge_jni.dll" "$testDir/data" resources
& "$env:JAVA_HOME/bin/java.exe" -Xms128m -Xmx128m -cp $testDir SurgeValidation "$testDir/surge_jni.dll" "$testDir/data"
~~~

## 接口与音色

桥接测试输出 `JNI checks passed`。检查了异步创建与跨线程移交、错误线程拒绝、取消和重复关闭、两个实例独立编辑、同键不同 noteId、零力度、CC64/120/123、弯音、触后和 note expression。偏移 0、31、32、191 及跨调用余帧覆盖了 32 帧处理边界。事件向上对齐到下一个内部块，最多延后 31 帧（0.646 ms）。实际按键到扬声器的延迟需要在游戏中测量。

读取 766 个参数槽和显示值，测试了批量写入、宏、调制路由、步进、MSEG、LFO、频谱、示波器、FX、Scala、脚本、波表导入、快照、PCM 读回、跨实例状态恢复及中文 FXP 路径。原生生成的 OSC、ADSR 和滤波器响应各测两组场景。先选择 Sine，再一次批写 Classic 和第一个动态参数 0.375，立即读回与渲染后读回均为 0.375。另验证 OSC 剪贴板及波表采样值粘贴。 滤波器在相邻 FFT 频点间按 dB 插值，Bass 4 的第一组滤波器用 4,096 点预览时，开头三点为 -0.0379548、-0.0380497、-0.0381447 dB。ADSR 在相邻原生块输出间按采样时间插值，保留稳定延音段。

遍历 128 个调制预设，逐一检查 MSEG 结构往返，允许总时长为正且个别段为零的曲线。资源测试逐一切换 201 个波表并预览、295 个 FX 预设和 336 个 FLAC 卷积响应。IR 加载耗时 P50/P95/P99/最大值分别为 0.2465/3.3653/7.4595/9.8276 ms，含 JNI 额外检查。该操作可能超过单块的 4 ms 预算。

### 脚本与 FXP 互操作

运行期每次外层 Lua 调用设置指令计数钩子。Formula 和脚本定义阶段的预算为 100,000，波表脚本初始化和每帧生成为 2,000,000。桥接测试主动触发语法错误、非有限输出、超预算和 generate 运行错误，再检查原有公式和后续有效脚本。输出中的 Lua syntax error 属于该测试。指令数约束无法限制所有 C 函数的耗时和内存分配。脚本、FXP 和原始状态限可信本地输入。

构建工具直接使用 Surge 的完整 Lua 波表求值器处理工厂脚本，13 个 .wtscript 生成 11,264,156 字节 .wt 派生资源。生成后通过 load_wt_wt 读回，以 memcmp 验证第 0 层每帧的浮点采样与原始 Lua 输出逐字节一致。游戏通过原始脚本的相对路径查找 data/dpiano-waves 下对应的 .wt，同时保留脚本文本。编辑后重新执行高计算量脚本仍可能超过运行时预算。

另用独立 C++ 进程直接调用相同版本的 SurgeSynthesizer 及上游未改动的 SurgeStorage.cpp 和 FXP 读写逻辑。载入 Java 导出的 710,108 字节文件后，验证卷积类型 31、左声道 1,152,000 字节、两帧波表及第六步 0.75。C++ 改写为 0.25 并导出 710,218 字节文件，Java 重新加载读到 0.25。该次测试使用独立临时程序，未运行桌面图形界面、DAW 或网络同步。

### 工厂音色

打包数据共 1,815 个文件、62,858,069 字节（含派生资源），含 201 个波表及 641 个 FXP（24,096,384 字节）。依次加载每个 FXP，按 MIDI 60、力度 100 演奏 96 个 192 帧块，再释放 32 块。总计 82,048 块，全部采样值有限。无外部输入时，Templates 中 4 个 Audio In 和 Vocoder 中 Noise、Pop、Solo 的峰值低于 1e-6。38 个预设浮点峰值超过 1，最大 7.722657。较早测试有 34 个超过 1，部分音色随运行变化。

| 操作（ms） | P50 | P95 | P99 | 最大 |
|---|---:|---:|---:|---:|
| 创建实例，32 次 | 37.8678 | 47.0121 | 53.3751 | 53.3751 |
| 销毁实例，32 次 | 1.0021 | 1.6721 | 1.7159 | 1.7159 |
| 载入 FXP | 1.8423 | 3.6961 | 10.9450 | 27.1470 |
| 单个音色渲染 192 帧 | 0.0282 | 0.0514 | 0.0974 | 9.8150 |

## 多实例压力测试

每个实例载入 Bass 4，按从 36 起的连续 MIDI 音符，力度 96。预热 64 块，计时前后确认所有 noteId 仍活动。每组单线程连续 1,000 次，每次串行渲染全部实例的 192 帧立体声，采样率 48 kHz。计时包括 Java 调用和 JNI，未接入 Minecraft、混音、OpenAL 或音频设备。

| 实例 × 每实例复音 | P50 ms | P95 ms | P99 ms | 最大 ms |
|---|---:|---:|---:|---:|
| 1 × 8 | 0.0520 | 0.0683 | 0.0829 | 0.3571 |
| 1 × 16 | 0.0937 | 0.1250 | 0.1866 | 0.4324 |
| 1 × 32 | 0.1788 | 0.2568 | 0.3380 | 0.5082 |
| 2 × 8 | 0.1043 | 0.1453 | 0.2400 | 0.5060 |
| 2 × 16 | 0.1894 | 0.2504 | 0.3887 | 0.6590 |
| 2 × 32 | 0.3640 | 0.4806 | 0.6951 | 0.7568 |
| 4 × 8 | 0.2109 | 0.2664 | 0.4237 | 0.5360 |
| 4 × 16 | 0.3858 | 0.5067 | 0.7182 | 0.8766 |
| 4 × 32 | 0.7399 | 0.9667 | 1.0794 | 1.6591 |
| 8 × 8 | 0.4291 | 0.5637 | 0.6548 | 1.0635 |
| 8 × 16 | 0.7731 | 0.9098 | 1.0824 | 1.4457 |
| 8 × 32 | 1.4911 | 1.9398 | 2.0533 | 2.5135 |

本轮各组合耗时均小于 4 ms。较早测试 8 × 32 出现 1 次超时（4.9736 ms，P99 2.3524 ms）。实际设备欠载还取决于调度和播放缓冲。

Windows Get-Process 读取整个 Java 进程的工作集 / 私有内存（MiB），含 JVM 和原生分配。创建销毁测试后为 116.5 / 288.3，1、2、4、8 实例分别为 150.2 / 331.0、144.0 / 333.0、183.9 / 395.7、247.7 / 504.4，全部关闭后为 90.5 / 258.4。
