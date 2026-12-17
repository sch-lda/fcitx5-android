# 离线语音构建

识别配置、QNN 错误处理补丁参考 [LyraIME `87874092`](https://github.com/Carlson24/LyraIME/tree/87874092034f23c028251ad715613c2c98a0e9ed)。Kotlin JNI 接口来自 [sherpa-onnx `5d2bd37d`](https://github.com/k2-fsa/sherpa-onnx/tree/5d2bd37de78b223a2e8e00e25483d12c5b164299)，协议见 [LICENSE](LICENSE)。

Windows PowerShell 7（需要 Android NDK `29.0.14206865`、CMake `4.1.2`、Git、Python 3）：

```powershell
git submodule update --init --recursive
$env:ANDROID_HOME = 'E:\Android\Sdk'
$env:GRADLE_USER_HOME = 'E:\Android\.tools\gradle-user-home'
$env:VOICE_RUNTIME_DIR = Join-Path $PWD 'build\voice-runtime'
.\third-party\sherpa-onnx\build-android.ps1 -OutputDir $env:VOICE_RUNTIME_DIR -QnnSdkRoot 'E:\qairt\2.51.0.260929'
.\gradlew.bat :app:assembleRelease -PbuildABI=arm64-v8a
```

`-QnnSdkRoot` 指向解压后的 [Qualcomm QAIRT Community SDK 2.51.0.260929](https://softwarecenter.qualcomm.com/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/2.51.0.260929/v2.51.0.260929.zip)，不指定时编译 CPU 运行库。小企鹅原生组件仍使用项目自己的 NDK/CMake 设置，并依赖 ECM 和 Gettext。可通过原项目的 `SIGN_KEY_FILE`、`SIGN_KEY_PWD`、`SIGN_KEY_ALIAS` 配置签名。

在「虚拟键盘 → 离线语音输入」安装模型、授权麦克风并启用空格键语音输入。长按空格键说话，松手上屏。QNN 和 CPU 使用不同的 960 ms 中英双语模型包，模型可从 GitHub 下载或导入原始 `.tar.bz2`，安装后可断网使用。语音功能支持 Android 8.1 及以上，QNN 自动选择需要 Android 12 及以上。

| QNN HTP | 骁龙 SoC |
| --- | --- |
| V68 | SM8350 |
| V69 | SM8450、SM8475 |
| V73 | SM8550 |
| V75 | SM8650 |
| V79 | SM8750 |
| V81 | SM8850 |
