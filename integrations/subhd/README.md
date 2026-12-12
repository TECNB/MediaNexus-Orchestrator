# 定向补充的服务器浏览器

在字幕管理选好电影版本或季，点击「定向补充」。默认先用 [ASSRT](https://assrt.net/api/doc) 查中文文件清单，未命中、限流、服务不可用、首选包无匹配视频或自动预览耗尽格式候选时尝试 SubHD。也可手动切站或选包，手选包不自动切换。SubHD 用首屏，先按季名搜索，未匹配时退回片名。排名不保证时间轴同步，确认补充才写入本地。

ASSRT 使用后端 `MEDIANEXUS_ASSRT_TOKEN_ENCRYPTED`，由现有 `SettingsCipher` 以 `subtitles.assrt.token` 作用域加密。只向 HTTPS API 发送授权头；文件使用站方签名链接（可能为 HTTP），限对应条目的 ASSRT 文件域，不跟随重定向。未配置时提示并回退。每个后端实例 60 秒内最多 5 次 API 调用，搜索和详情合计；非空 ASSRT 搜索缓存 5 分钟。两站原包均按账号和来源隔离，最多 64 MiB，命中不续期，1 小时后失效。预览计划独立生成，关闭预览不清除原包。SubHD 滚动 24 小时成功取包 40 次后暂停自动下载，仍可手动重试。内存计数和缓存随后端重启清零，站点限制仍有效。

## 发布与接手

`bash deploy.sh --subhd` 从 Media 根发布后端 main 的浏览器代码，可同时传 `--backend --frontend`。`install.sh` 仅更新专用 `subhd-playwright-lab` 中的浏览器进程，复用运行中的 X99、Playwright、noVNC 与 `/lab/profile`。不向公网映射搜索与下载端口。后端通过网站网络的 `subhd-browser:8786` 访问，容器不能访问媒体库。首次安装保留原实验脚本，更新失败时尝试重启前一版。

若遇到微信验证，管理员通过 `ssh -F docs/oracle/oracle-ssh.conf -N -L 16080:127.0.0.1:16080 oracle-media` 在本机打开 `http://127.0.0.1:16080/vnc.html`，完成站点提示，关闭已验证的下载标签页，再从字幕管理重试。不要公开转发桌面端口。容器重启后需要恢复原有显示器和 noVNC，再执行浏览器发布。浏览器没有后台任务队列。

## 检查

在本目录执行 `python3 -B -m unittest test_browser.Match.test_daily_limit` 检查日限额。后端用 `mvn -Dtest=LocalSubtitleImportTest#targetedSubhd+assrtReuse+assrtSeasonAndQuota test` 检查来源绑定、缓存、限流、预览和确认。真实页面验收停在预览并取消。
