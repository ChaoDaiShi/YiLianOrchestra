# 涟桥 Windows 执行代理

在项目根目录运行。需要 Python 3.11 或更新版本，以及能在本机命令行运行的 Blender。

## 配对和启动

先在已登录的涟桥界面生成一次性配对码。在 Windows 上指定要授权搜索的根目录和 Blender 可执行文件。

```powershell
python windows/taskbridge_agent.py pair --api-url 'https://你的服务地址' `
  --code '一次性配对码' --name '工作室电脑' --directory 'D:/已授权项目' `
  --blender 'E:/SteamLibrary/steamapps/common/Blender/blender.exe'
python windows/taskbridge_agent.py run
```

配对配置保存在 `%LOCALAPPDATA%/YiLianOrchestra/TaskBridge/agent.json` 中，包含设备凭据。可通过 `--config` 指定配置路径。常驻时代理定期向服务确认在线状态，断网时继续轮询。使用 `Ctrl+C` 停止后，再次运行 `run` 即可恢复已完成结果的提交。用同一配置同时运行一台代理。`run --once` 可用于检查并处理一个任务。

查找任务只回传候选相对路径、大小和 SHA-256。用户在涟桥界面选择源工程和帧号并批准后，代理领取渲染任务，等待服务端确认接收，再验证所选源文件的大小和哈希。原始 `.blend` 保存在 Windows，生成的 PNG 和执行回执会回传。PNG 上限为 20 MiB，超限时本机仍保留预览。

查找和渲染期间每 15 秒续租。租约失效时停止 Blender，依服务端状态处理。已完成的候选或结果写到配置旁的 `.outbox` 目录，临时失败时按最长 60 秒的间隔重试，恢复后补交。已确认、执行结果未知的任务不会在重启时重跑。对网络服务使用 HTTPS，Windows 本机环回联调可使用 HTTP。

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
