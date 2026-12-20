# Adult 只读播放隔离演练

仅供独立 Linux 演练环境使用。使用独立 Compose 项目、数据库、SmartSTRM 配置、Emby 库副本和 STRM 副本，禁止连接生产控制面。脚本只输出 Compose 覆盖配置或做只读检查，不会创建挂载目录、挂载文件系统、启停容器或修改指针。

## 路径和边界

| 消费者 | 读取 Adult 的容器路径 | 用途 |
| --- | --- | --- |
| SmartSTRM、Emby | `/srv/media/CloudNAS/PikPak/Media/Adult` | 只读子挂载，保留原媒体路径和已有 STRM 内容 |
| Java | `/run/medianexus/adult-read` | 只读验收别名，仅在隔离环境开启 |
| Java、宿主 | `/srv/media/CloudNAS/PikPak/Media/Adult` | 保留原 CD2 路径和权限，整理仍使用 CD2 官方 WebDAV 挂载 |

三容器都保留原有同路径 `/srv/media/CloudNAS` 父卷和 `rslave` 传播。SmartSTRM、Emby 的父卷只读，Java 父卷读写。覆盖只针对两个播放消费者的 Adult 子目录。Java 的别名不进入 SmartSTRM 请求、STRM 内容或 Emby 索引。保留 `Other/电报`、`Other/色花堂`、JAV 和手动目录的原相对路径，不改 Emby 扫描根、色花堂入口链接或电报库的排除文件。

## 启动与验收

1. 先停演练环境的三个消费者。确认 CD2 已启动、CloudNAS 父卷可用、原目录 `/srv/media/CloudNAS/PikPak/Media/Adult` 实际存在。父卷只读时 Docker 无法创建目标。缺失时先恢复原挂载，禁止用 mkdir 或空目录绕过。确认原 Adult 任务的 SmartSTRM 是唯一 STRM 写者，**关闭自动清理、删除同步、实时监视、原生定时扫描和其他自动写入任务**，只接受显式触发。演练覆盖配置还会关闭 Java 的全局 SmartSTRM 定时同步和旧 rclone 试点。镜像中须启用 SmartSTRM、CD2 整理和 Adult 整理，使用原媒体前缀。
2. 使用已经配置好的隔离 rclone remote 和独立空挂载点。以下命令在独立进程中保持前台运行。仅向容器所需的用户授予读取权限。若需要 `--allow-other`，先确认 FUSE 策略与宿主访问范围。不得挂在 CloudNAS 内。

   ```sh
   rclone mount adult-lab:Media/Adult /mnt/medianexus-adult-read --read-only --devname medianexus-adult-read --allow-other
   ```

3. 在 Docker 所在 Linux 宿主执行下列命令。示例假设演练基础文件名为 `lab.yml`，服务名依次为 SmartSTRM、Emby、Java。基础文件必须已有这三个服务，其他依赖须预先就绪。按实际名称替换。先检查宿主，再启动两个消费者，最后启动 Java。检查容器挂载需要读取对应进程的 `/proc` 权限。不要输出含凭据的完整 Compose 配置。

   ```sh
   set -eu
   ./playback.py preflight
   ./playback.py render smartstrm emby backend > adult-read.lab.json
   lab_compose() { docker compose -p adult-read-lab -f lab.yml -f adult-read.lab.json "$@"; }
   lab_compose config --quiet
   lab_compose up -d --no-deps --force-recreate smartstrm emby
   lab_compose up -d --no-deps --force-recreate backend
   ./playback.py verify "$(lab_compose ps -q smartstrm)" "$(lab_compose ps -q emby)" "$(lab_compose ps -q backend)"
   ```

4. 验证挂载设备一致、只读属性、父卷传播以及 JAV、电报、色花堂均可访问。脚本只检查路径和挂载信息，不能证明远端账号归属、SmartSTRM 开关或视频可播放。用隔离样本分别检查原指针内容、Emby 对应库路径以及 Range 播放。手动与 JAV 交付还会按大小检查 Java 只读别名和 SmartSTRM 的目录视图。论坛在提交和收录前检查别名。Telegram 仍沿用目录刷新和原有观察流程，提交前检查播放目录。单批手动任务仍需所有条目结清或隔离后才交付。

## 失联和回退

挂载缺失、设备不符、可写或被遮挡时禁止启动或继续演练。失联时暂停消费者和刷新任务，不能根据空列表删除指针。Java 启动检查和运行期读取失败会阻止相应交付，不能替代外部健康监测。只读 FUSE 缓存命中也不能证明网络健康。重挂后须重建容器并重新验证，私有绑定可能仍引用旧设备。

回退时先用上面的 `lab_compose stop backend smartstrm emby` 停止消费者，确认原 CD2 目录可读。仅使用基础文件重建三个容器，移除演练子挂载和 Java 开关，再按原指针逐库抽查。最后停止独立 rclone 进程。不要删除或重建 STRM 库。

```sh
docker compose -p adult-read-lab -f lab.yml up -d --no-deps --force-recreate smartstrm emby
docker compose -p adult-read-lab -f lab.yml up -d --no-deps --force-recreate backend
```
