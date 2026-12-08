# Android 屏幕辅助

在「权限中心」开启助手悬浮入口，在要识别的应用上点悬浮按钮，再选择「识别当前屏幕」。Android 会显示本次采集确认。确认后应用取得一帧、停止屏幕采集，并在本机识别文字。快捷面板显示结果，可以复制或打开全文审阅。

也可在助手底部打开「屏幕识别」，直接识别当前显示内容，或选择本机图片。通过系统截图的分享菜单传入图片时，仍会先显示预览并等待确认。

识别结果可在面板内编辑。点「复制文字」会写入系统剪贴板。点「填入助手草稿」会把当前文字追加到助手输入框，助手仍需本人点击发送。清除图片或退出面板会丢弃面板内的图像和未转交的识别结果。

识别使用随 APK 打包的 `com.google.mlkit:text-recognition-chinese:16.0.1`。应用把预览图像传给 ML Kit 的本机识别器，无须在首次识别时联网取模型，也不会把截图或 OCR 文本自动发送给万象序服务。Google 另有通用 SDK 诊断、设备信息与使用指标的数据说明。[ML Kit 官方集成说明](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) · [ML Kit Android 数据披露](https://developers.google.com/ml-kit/android-data-disclosure)

当前屏幕入口使用 Android `MediaProjection` 单次会话和屏幕采集前台服务。会话完成即释放屏幕采集资源。Android 限制截图的窗口遵循系统行为。想撤回悬浮窗、麦克风、通知、日历或使用情况访问，可从权限中心进入相应设置。
