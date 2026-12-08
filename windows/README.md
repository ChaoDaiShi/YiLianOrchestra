# 涟桥 Windows 执行代理

在项目根目录运行。需要 Python 3.11 或更新版本，以及能在本机命令行运行的 Blender。

## 安装到 Windows 用户目录

在 PowerShell 中使用当前 Windows 用户安装。可先预览安装目录和登录任务，再执行文件安装。

```powershell
$agentHome = Join-Path $env:LOCALAPPDATA 'YiLianOrchestra/TaskBridge'
./windows/Install-TaskBridge.ps1 -InstallDirectory $agentHome -StartAtLogon -DryRun
./windows/Install-TaskBridge.ps1 -InstallDirectory $agentHome
```

安装后可用 `python "$agentHome/taskbridge_agent.py"` 执行下节的 `pair` 和 `run`。选择其他安装目录时，将 `--config` 指定为该目录下的 `agent.json`。配对成功后，如需随当前 Windows 用户登录启动，再运行安装脚本并加上 `-StartAtLogon` 来注册 `YiLian-Orchestra-TaskBridge` 登录计划任务。

已安装后，运行 `& "$agentHome/Manage-TaskBridge.ps1" -Action Status` 查看依赖探测、设备状态、构建版本和日志。`Pair` 支持按提示输入服务地址、一次性码和目录。`Start` 与 `Stop` 管理后台任务。关停后可用 `Configure -Directory 'D:/选定目录' -Blender 'D:/Blender/blender.exe'` 更新授权目录或实际软件路径。`EnableAtLogon` 和 `DisableAtLogon` 修改登录启动方式。`Uninstall` 移除程序和登录任务，保留设备配置、待交回执与日志。云端撤权在客户端涟桥中操作。

## 配对和启动

先在已登录的涟桥界面生成一次性配对码。在 Windows 上指定要授权搜索的根目录和 Blender 可执行文件。

```powershell
python windows/taskbridge_agent.py pair --api-url 'https://你的服务地址' `
  --code '一次性配对码' --name '工作室电脑' --directory 'D:/已授权项目' `
  --blender 'E:/SteamLibrary/steamapps/common/Blender/blender.exe'
python windows/taskbridge_agent.py run
```

配对配置保存在 `%LOCALAPPDATA%/YiLianOrchestra/TaskBridge/agent.json` 中。设备令牌由当前 Windows 用户的 DPAPI 加密，旧配置首次启动时就地转换。更换 Windows 用户或电脑时重新配对。可通过 `--config` 指定配置路径。

配对及每次启动时，代理查询 Blender 可执行文件的真实版本，向服务登记版本及查找、渲染预览能力。常驻时代理定期续报在线状态，断网时继续轮询。使用 `Ctrl+C` 停止后，再次运行 `run` 即可恢复已完成结果的提交。用同一配置同时运行一台代理。`run --once` 可用于检查并处理一个任务。

查找任务只回传候选相对路径、大小和 SHA-256。用户在涟桥界面选择源工程和帧号并批准后，代理领取渲染任务，等待服务端确认接收，再验证所选源文件的大小和哈希。原始 `.blend` 保存在 Windows，生成的 PNG 和执行回执会回传。PNG 上限为 20 MiB，超限时本机仍保留预览。

授权目录内没有同名工程时，可用系统分享或手工将选定的原件复制到该目录，然后在涟桥任务中确认重新查找。代理会沿用原设备和任务，重新给出候选供确认。

查找和渲染期间每 15 秒续租。租约失效时停止 Blender，依服务端状态处理。已完成的候选或结果写到配置旁的 `.outbox` 目录，临时失败时按最长 60 秒的间隔重试，恢复后补交。已确认、执行结果未知的任务不会在重启时重跑。对网络服务使用 HTTPS，Windows 本机环回联调可使用 HTTP。

可在配对时传入 `--render-timeout 秒数` 保存任务渲染时限，或在 `run` 时覆盖。超时后代理停止本次 Blender 进程并提交 `BLENDER_TIMEOUT` 失败回执。单次本机预览使用 `render --timeout 秒数`。

## 本机查找和预览

```powershell
python windows/taskbridge.py find --directory 'D:/已授权项目' --name 'CampusScene.blend'
```

查找会列出同名工程相对于授权目录的位置、字节数和 SHA-256。多个候选会返回 `confirmation_required`。从列表确认工程后，将其相对路径交给 `render`。Blender 已加入 `PATH` 时可以省略 `--blender`。

```powershell
python windows/taskbridge.py render --directory 'D:/已授权项目' `
  --file '校园/实景/CampusScene.blend' --frame 7 `
  --blender 'E:/SteamLibrary/steamapps/common/Blender/blender.exe'
```

PNG 保存在源文件旁边，名称包含帧号。标准输出为 JSON，记录源工程和预览的相对路径、大小及 SHA-256，以及帧号、图像尺寸和 Blender 退出码。渲染进程成功退出且生成可核验的 PNG 后返回 `succeeded`。查不到工程或执行失败时，进程退出码为 `1`。

两种运行方式都以当前场景相机生成预览，关闭 Blender 自动脚本、合成器、视频序列和多视图。工程引用的外部资源仍由 Blender 按工程配置读取。

## 验收

安装服务端虚拟环境依赖后，可在 Windows 运行自动验收。烟雾测试启动临时 API 和 SQLite，完成配对、同名候选确认、重启代理和 PNG 回传，并自动关闭测试进程。`--port` 可以指定其他空闲端口。

```powershell
python -B -m unittest discover -s windows -v
python -B windows/smoke_taskbridge_agent.py --blender 'E:/SteamLibrary/steamapps/common/Blender/blender.exe'
```

在隔离数据库中演练正式账号和缺失后的重查时，设置 `TEST_TASKBRIDGE_DATABASE_URL`，给烟雾测试追加 `--production --retry-lookup`。测试将生成文件复制到代理的临时授权目录，覆盖原位缺失、重新查找、批准及预览回传。
