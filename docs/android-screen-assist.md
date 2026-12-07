# Android 屏幕辅助

在系统截完图后，从截图分享菜单选择「忆涟·万象序」。也可以在助手底部点「截图识字」，通过系统文件选择器选一张图片。应用前台显示预览，只有点击「确认在本机识别」才开始 OCR。多张截图请逐张处理。

识别结果可在面板内编辑。点「复制文字」会写入系统剪贴板。点「填入助手草稿」会把当前文字追加到助手输入框，助手仍需本人点击发送。清除图片或退出面板会丢弃面板内的图像和未转交的识别结果。

识别使用随 APK 打包的 `com.google.mlkit:text-recognition-chinese:16.0.1`。应用把预览图像传给 ML Kit 的本机识别器，无须在首次识别时联网取模型，也不会把截图或 OCR 文本自动发送给万象序服务。Google 另有通用 SDK 诊断、设备信息与使用指标的数据说明。[ML Kit 官方集成说明](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) · [ML Kit Android 数据披露](https://developers.google.com/ml-kit/android-data-disclosure)

这个入口读取用户通过系统分享或 `OpenDocument` 授权的单张图片。持续截屏、MediaProjection 和后台读取其他窗口不在此流程内。系统限制截图的页面遵循系统行为。
