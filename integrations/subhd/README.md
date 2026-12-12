# 定向补充的服务器浏览器

在字幕管理选好电影版本或季，点击「定向补充」。页面自动搜索、取回首选包并显示本地预览。选择其他来源会重新下载，只有确认补充才写入本地。搜索使用 SubHD 首屏，先按季名搜索，未匹配时退回片名。排名依据版本信息，不保证时间轴与音轨同步。

## 发布与接手

`bash deploy.sh --subhd` 从 Media 根发布后端 main 的浏览器代码，可同时传 `--backend --frontend`。`install.sh` 仅更新专用 `subhd-playwright-lab` 中的浏览器进程，复用运行中的 X99、Playwright、noVNC 与 `/lab/profile`。不向公网映射搜索与下载端口。后端通过网站网络的 `subhd-browser:8786` 访问，容器不能访问媒体库。首次安装保留原实验脚本，更新失败时尝试重启前一版。

若遇到微信验证，管理员通过 `ssh -F docs/oracle/oracle-ssh.conf -N -L 16080:127.0.0.1:16080 oracle-media` 在本机打开 `http://127.0.0.1:16080/vnc.html`，完成站点提示，关闭已验证的下载标签页，再从字幕管理重试。不要公开转发桌面端口。容器重启后需要恢复原有显示器和 noVNC，再执行浏览器发布。浏览器没有后台任务队列。

## 检查

在本目录执行 `python3 -B -m unittest test_browser.Match.test_season_and_movie` 检查目标与排序。后端用 `mvn -Dtest=LocalSubtitleImportTest#targetedSubhd test` 检查来源绑定、预览和确认。真实页面验收停在预览并取消。
