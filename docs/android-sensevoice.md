# Android 端侧语音输入

助手和言涟共用「语音」入口。首次点「下载模型」获取约 239 MB 的 SenseVoiceSmall INT8 模型。安装完成后，点「开始录音」并按系统提示允许麦克风。单次最多录制 30 秒。点「完成录音」后，由设备上的 sherpa-onnx 进行转写，识别出的文字填入当前草稿。用户可编辑后自行发送或提交。语音菜单仍提供 Android 系统语音。

模型支持普通话、粤语、英语、日语和韩语，由 SenseVoice 自行识别语言。下载只获取固定版本的公开模型和词表。模型保存在应用私有目录，录音在内存中转写。退出录音或让应用进入后台会停止本次录音。已下载模型可在断网时使用。

Android 构建使用 [sherpa-onnx v2.0.3 的官方 CPU AAR](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.3)。Gradle 会从官方发布页解析 `sherpa-onnx-static-link-onnxruntime-2.0.3.aar`。构建机如无法由 Gradle 联网，可把该官方文件放在项目的 `.local/sensevoice/`，构建会优先使用该文件。模型版本、出处和许可见 [上游固定模型版本](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/tree/2365baeacb507f821a0c8120fcee3d484dba7a07)。

DeepSeek 密钥由服务端的本机 `.local/deepseek.key` 配置。端侧录音和转写与 DeepSeek 配置独立。
