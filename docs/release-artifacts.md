# 正式发布工件

`Production release artifacts` 是 GitHub Actions 中的手动工作流。它对指定提交构建并验收 Android、Windows、Web 与服务端部署包。正式文件统一从本次运行的 `production-release-<提交 SHA>-<运行次数>` artifact 下载。签名步骤借用 GitHub Environment 的密钥访问权限，工件工作流不部署服务。

## 配置

| 配置位置 | 名称 | 值 |
| --- | --- | --- |
| 仓库 Actions variable | `ORCHESTRA_PUBLIC_HOST` | 已部署生产 API 的公网 DNS 名，不带协议或路径 |
| `production` Environment secret | `ANDROID_RELEASE_KEYSTORE_BASE64` | 已授权签名密钥库文件的 Base64 |
| `production` Environment secret | `ANDROID_RELEASE_KEYSTORE_PASSWORD` | 密钥库口令 |
| `production` Environment secret | `ANDROID_RELEASE_KEY_ALIAS` | 正式应用密钥别名 |
| `production` Environment secret | `ANDROID_RELEASE_KEY_PASSWORD` | 正式应用密钥口令 |
| `production` Environment variable | `ANDROID_RELEASE_CERT_SHA256` | 对应公开签名证书的 SHA-256 指纹，可带冒号 |

前置检查要求实际域名的 HTTPS 证书受信任，`/health` 返回 `status: ok`，`/v1/accounts/config` 返回 `mode: production`。使用正式 API 地址构建 Android，候选源码构建与签名位于不同 runner。签名步骤从 Environment 读取所需值，临时密钥库随签名步骤清除。密钥缺失或指纹不匹配时，运行会停止在签名步骤，正式工件不会汇集。

候选提交先通过 [生产真实性门禁](../.github/workflows/production-authenticity.yml)，包括空数据库和全新浏览器、Android 新安装、受限工作流和回执证据测试。失败会阻断候选构建和签名。正式 APK 校验内置的 API 地址和候选 SHA。

## 运行和取件

1. 确认工作流已进入仓库默认分支。准备已经推送且验收过的代码提交，读取完整的 40 位 SHA。
2. 打开仓库 **Actions → Production release artifacts → Run workflow**，填写 `candidate_sha`。工作流校验候选 checkout，并始终用同一份提交生成各端工件。
3. 从成功运行的最终 artifact 下载并解包。内部 `intermediate-*` 项用于同一次运行传递候选文件。
4. 在解包目录运行 `sha256sum --check SHA256SUMS.txt`，然后按 `README.md` 使用各项工件。部署包中的 `docs/database-deployment.md` 包含 Compose、结构版本与数据库恢复说明。

最终工件包含一个通过生产证书指纹核验的 Android APK、已解包并验收安装的 Windows ZIP、Web 静态构建、后端与知涟部署源码包，以及签名和 Windows 审计记录。知涟部署包带候选提交中公开的种子数据与运行代码。现场审核库按部署文档单独管理。

## 本地复跑

从准备发布的干净 checkout 执行。预检使用已配置且可访问的实际 API。验收脚本自行输出缺失配置字段。

```powershell
$env:CANDIDATE_SHA = (git rev-parse HEAD).Trim()
python .github/scripts/release_artifacts.py preflight
```

在 `android` 目录使用 SDK 36 与 JDK 21 构建 release 变体。实际发布值由预检确认。`assembleRelease` 输出 `app/build/outputs/apk/release/app-release-unsigned.apk`。

```powershell
cd android
$env:ORCHESTRA_BUILD_SHA = $env:CANDIDATE_SHA
$env:ORCHESTRA_MODE = 'production'
.\gradlew.bat --no-daemon :app:assembleRelease "-PorchestraApiUrl=https://$env:ORCHESTRA_PUBLIC_HOST"
cd ..
python .github/scripts/release_artifacts.py check-apk android/app/build/outputs/apk/release/app-release-unsigned.apk "https://$env:ORCHESTRA_PUBLIC_HOST" $env:CANDIDATE_SHA
```

本地结构验收可使用独立目录、明确保留的测试域名和一次性测试密钥。按工作流中的 `zipalign`、`apksigner sign` 与 `apksigner verify` 次序复跑，再用 `aapt dump badging` 核对应用 ID 和调试属性。

服务端和 Windows 归档直接读取指定提交。以下命令在项目根目录调用，输出位置为临时目录。

```powershell
$output = Join-Path $env:TEMP 'orchestra-artifact-check'
$api = "https://$env:ORCHESTRA_PUBLIC_HOST"
python .github/scripts/release_artifacts.py server . $env:CANDIDATE_SHA $output
python .github/scripts/release_artifacts.py windows . $env:CANDIDATE_SHA $output $api
```

在 `web` 目录运行 `npm ci`、`node --test` 和 `npm run build`，将 `dist` 打包为 `YiLian-Orchestra-Web.tar.gz`。Windows ZIP 解包后依次运行 `Install-TaskBridge.ps1 -DryRun`、指定临时用户目录的安装，以及安装目录中 `taskbridge_agent.py --help`。完整目录可用 `release_artifacts.py finalize <目录> <候选 SHA> <API URL>` 复跑说明和校验清单生成。
