# 专属浏览器交接

只经 Media 根 `./deploy.sh --dry-run --backend --frontend --books --books-browsers` 预演，通过后去掉 `--dry-run`。安装器不创建归属标记，不接管已有 owner。无交接参数不动旧启动器；已有 owner 的后续发布必须先制定保留或收回计划，不能并行挂载。

`assets.py` 核对本机 MCR Playwright Python 1.65.3 noble ARM64 基础镜像 ID 和构建后层前缀；仅取固定 PyPI wheel（`requirements.txt` SHA-256）与 Microsoft 官方 seccomp（固定 SHA-256，漂移拒绝）。独立 wheels 上下文断网安装。策略只限该容器：保留 Chromium 沙箱与 AppArmor，允许沙箱内部 chroot、拒绝 io_uring、clone3 返回 ENOSYS；UID/GID 1001、全删能力、禁止提权、只读根、独立 tmpfs。无宿主端口、调试端口、Docker 接口和个人登录副本。每源独立内部网络，只通过无卷网关 CONNECT 对应站点 HTTPS，worker 只读挂 0700 目录内的 0600 Unix socket。

1. 记录旧容器 ID、唯一原卷设备与 inode、UID、启动与恢复策略；核对 `Last Version` 159.0.8154.6、镜像、网络和卷。若旧启动器运行时已有标记，停止交接并核实。新镜像先用空临时目录、断网 `smoke`，再验证网关；逐源禁用旧自动重启，仅向 PID、锁和协议一致的唯一 Chrome 客户端发送正常退出请求 `WM_DELETE_WINDOW`，不杀进程。确认容器退出、原挂载释放、无其他挂载/持有者或 Chromium 锁、身份一致。残留链接一律不交接；仅在未启动新 owner、未签标记、无实际持有者且三条均为原启动器的失效链接时，允许原容器原样恢复，由原浏览器判断能否启动，不清锁。`BROWSER_RECOVERY_REQUIRED` 需要人工核对，该源保持关闭。
2. `KXO_RELEASED_AWAIT_OPERATOR` 后仅授权运维可在 180 秒内通过保护通道独立确认。对本次根专属 `kxo.release` 加排他锁，核对首行旧容器完整 ID、设备与 inode，复核停机、独占、版本及恢复条件。按 [KXO 契约](../manga/README.md) 排他新建标记、核对内容和权限，向同一有锁记录追加其十进制 inode 及换行，落盘后释放锁。不能预置、代签用户声明或复制登录态。门禁收回记录，再核验停机、独占、身份及标记才放行。漫画馆库存另有独立标记，缺失不推断库存。Z-Library 只用原专属卷和 `owner.serve(context)`，不用 KXO 标记。
3. `health` 仅测协议，登录和只读书目检索成功才对 Java 启用。异常时停止并移除本次新 owner 和网关，复核同卷完全释放，仅收回本次确认且 inode、内容和权限仍匹配的标记，恢复原容器和 `unless-stopped`。无法证明安全则保持禁用，报告人工核对，绝不清锁。人工回交同样先禁用来源、停 owner、核实释放、收回归属再启动原容器；禁止同时运行旧脚本。任何书架授权都不参与回退。
