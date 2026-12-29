# 专属浏览器交接

只经 Media 根 `./deploy.sh --dry-run --backend --frontend --books` 发布，每次最多追加一个动作，预演通过并获批后只去掉 `--dry-run`。默认不交接、不新授写权限，保留复核通过的现有来源和有效授权。Z-Library 单独使用 `--books-browser ZLIBRARY`。旧 KXO 单步和全量交接不能保证人工登录，先于停机拒绝。未核实的 owner、启动身份漂移或交叉挂载均拒绝。选中原桌面空闲至少 60 秒且无活动连接才允许交接。

## 已登记 KXO 维护

每步单独走上面的预演和正式门禁。开始前冻结两仓 main，直到恢复验收或新代交接完成。维护日志绑定两仓完整版本；若漂移，保留现场，另审兼容恢复方案，禁止强退、改日志、回拨主线或跳过新鲜门禁。维护期禁止并发发布、手动窗口及独立 IPC 客户端。仅接受 KXO 单来源。预演不持提交锁、不写维护日志、不排空、不停机。

手动写开着时普通站点发布拒绝。仅 f2193af 和登记旧代 b0859ee 可先 `--books-kxo java-upgrade`，双仓过门禁但只构建替换 Java，原 worker、书架、网站前端、Chrome 和手动授权均不切换。允许请求中断，任务按原断点续接。TERM 等待原进程退出，不强杀；检查数据库端旧连接关闭。已知残留连接恢复原容器，新 Java 明确健康失败恢复原镜像；异常退出、超时或结果不明保留 `.books-java-transition` 和 `before-books-java-*`，人工核对，禁重放。成功后 `.books-java-baseline` 绑定本代服务与原依赖。

仅已具提交锁与固定检查类的版本可 `--books-kxo-ingest disable`：正式切换前在同代 Java 已打开的私有文件上非阻塞取得 POSIX 读锁，与提交/恢复从校验到落库的写锁互斥；持锁核对旧代退出证据、数据库同账号会话与当前 Java 持有的连接、全表、暂存及 worker 空闲，通过才允许换服务，确认只读后才移除授权。迟交或未知保留原权限，不代发。既有成功历史仍阻断本路径，禁止删记录。已撤权的只读站点可先普通发布同步检查类。

1. `--books-kxo detach`：只读、扫描和追更均关、无授权文件，核对已登记暂存和全表。首版要求 KXO 任务及手动授权表均为空，其他来源无未决任务，无启用订阅；即使历史已完成也不自动销账。暂存只允许已知空锁。先完成含检查类的 Java 只读基线发布；安装器按当前实例 ID 在 Java 容器内通过 PropertiesLauncher 单次执行固定查询，复用正式 JDBC 环境配置和驱动，独立连接，不启动 Spring、迁移或监听端口。核对唯一内部网络、别名、DNS、数据库端身份及查询前后代际；缺类、非预期数据源、未知 JDBC 选项、查询不明或任何遗留意图均拒绝，不回退到 root。复用站点切换、配置备份和回退，确认 Java 无来源、worker 不挂 IPC 后才登记 DETACHED。
2. `--books-kxo recover` 恢复同代只读业务，不重授写。若解绑中断，仅原 worker 和备份配置未变且健康，或已完整解绑且 READY 时可恢复。RECOVERING 仅匹配事先持久化的目标镜像、配置摘要、worker 启动代、同次随机连接配置与健康后收尾，不能重切。接回必须另走文末管理员 API 验收；失败保留 AWAIT_ADMIN，仅复核续验。READONLY_RESTORED 或 DESKTOP_RESTORED 未归档时只复核相应终态再归档。混合状态人工对照 `before-books-*`，不重放未知切换。
3. 单独批准 `--books-kxo retire` 才进入不可直接重新绑定的阶段。精准旧代 b0859ee 只用 STATUS 和同代串行 health；必须已隔离业务、无其他消费者、无在途连接、独占卷锁和真实显示空闲，health 仅证明此前串行请求结束，不是 QUIET，也不能防止绕开运维锁的宿主操作。无法保证独占维护窗口就不要执行。新版 DRAIN 关闭业务、等待在途请求结束，QUIET 后核 STATUS QUIESCED。仅正常 TERM、无强杀兜底。记录 STOPPING 后不重发；仅同一代退出码零、无异常、套接字已清理且网关和挂载未漂移才继续原桌面恢复。DRAINING 丢回执仅在同代 QUIESCED 时可续；RESTORING 中断或状态不明停下人工核实。保留原登记与日志，不手工改回执或清锁。
4. 原桌面恢复健康、独占且原回执归档后，再按 `smoke → prepare → manual → finish` 执行原交接、本人确认和管理员验收。未登记新实例失败仍走既有 `rollback`，不冒充旧代 READY。每代新 IPC 目录；只有已归档身份、已退出且旧路径不存在的只读备份可保留。写授权仍需另行显式 enable。

### 唯一未决卷的受保护升级

仅已审定的 ef98da5（原前端 d0e2cd6）可在每步同时指定 `--preserve-kxo-task UUID`。按 `java-upgrade → ingest disable → detach → retire → smoke → prepare → manual → finish → ingest enable` 逐步执行；其中 ingest 动作用 `--books-kxo-ingest`，其余用 `--books-kxo`。不得同时执行任何其他发布、任务或交接。预演仅核对当时已安装的检查入口；首切正式执行才在旧提交锁内用目标镜像和服务数据源核实唯一暂停项、授权、意图及空闲。双仓检出同步，首次仅切只读 Java，原 worker 和浏览器暂不动。切换已知失败也只恢复只读，保留过渡记录。

原任务必须持续为单卷 DOWNLOAD/VERIFY、无产物、不可自动领取，目录仅含精确匹配的意图和空 sent。已使用额外机会、出现第二任务、其他文件、版本或证据漂移均拒绝。正式管理员验收和 READY 后才绑定新代。显式 enable 先核对同卷、原证据及空闲，再配置仅 KXO 手动和 Komga 扫描；新 Java 的任务路由在最终复核前拒绝访问。完成时归档冻结记录，不改变原任务或申请文件。原管理员额外申请是独立操作，不能由发布替代。

遇到 RELEASING、CHECKED、未归档 THAWED、Java 重建后临时放行凭据缺失或任何不明结果，先查同代、原记录、门状态和任务，停止自动续发。禁止删改冻结文件、补造临时凭据或重放。历史核销不在此路径内。

仅本次 0f53b55/ee4f9ca 已核实的 RELEASING 中断，可经根 `./deploy.sh --dry-run --books --backend --frontend --books-kxo-ingest complete --preserve-kxo-task 420cb00f-cef6-4e02-9c0e-36f7b0538d39` 复核，再仅去掉 `--dry-run` 执行一次。维护提交与运行版本分开校验，不同步检出、不切服务。发布锁及 Java 准入锁内绑定原始前向记录、完整冻结记录、服务启动代、进程和原 waiting 文件；复查授权、数据库、暂存、空闲和健康后才沿用 CHECKED、原文件原子改名、THAWED、归档。任何漂移、其他阶段或不明结果均停止，禁止重跑 enable 或收尾；归档不领取任务。

唯一未决卷的前向例外仅限已退役且原桌面恢复后的 4dc1cca/efcad19，经过 3dad980/ee4f9ca 隐私修复与单笔维护适配。根门禁按完整目标版本锁定，仅正式 prepare 在发布锁内以独占创建的 `.books-kxo-forward-v1` 留存原冻结证据、运行代和配置摘要。预演不写。同步中断、漏代、配置或运行变化均停下复核，禁止补写。prepare/manual/rollback 期间原只读网站保持整体不变，不挂新浏览器；finish 才验证目标网站与 worker，未变的书架按原契约保留。finish 已开始网站切换后失败，只用新隐私版本恢复业务解绑配置，不重启旧 Java 或旧网页；出现 KXO_FORWARD_RECONCILE_REQUIRED 须核实现场另审恢复，不自动续发。原 versions 始终指原冻结版本，正式验收绑定及后续 enable 按独立目标核对。

## KXO 同实例接入（隔离候选，缺可信桌面资源时禁止准备）

- 新建的 KXO 常驻有界面浏览器和对应离线自检容器使用 `--pids-limit 512`，CPU 仍为 1 核、内存仍为 `1100m`。KXO 出口网关、Z-Library 浏览器及其自检和出口网关仍为 160。此配置不会调整已运行实例或回退后的原桌面。
- `--books-kxo smoke` 是独立验收门禁，不执行交接。仅合入后经根入口预演及正式 SHA 校验；正式 smoke 同步两仓部署检出并构建独立 `medianexus-books-kxo` 镜像，不更新网站或原桌面。只接受 Chromium 沙箱及 `KXO_OFFLINE_RFB_CLOSED RAW` 或 `ZRLE` 两项回执。它不是线上登录、管理员可用或跨命名空间身份的证据。
- 桌面层仅在 KXO 构建。沿用构建前受限取材；`assets.DESKTOP` 锁定 Ubuntu Ports Noble ARM64 `universe/x/x11vnc` 0.9.16-10 和 `noble-security` 的 `main/libv/libvncserver` 两库 0.9.14+dfsg-1ubuntu0.2。固定 HTTPS 地址、字节数与 SHA-256；无候选包回退。镜像构建断网，二次校验，只解出可执行文件、两个运行库和版权材料，不执行包脚本，不装 Tk、不运行图形配置器。缺符号或版本不兼容则停止。镜像对外再分发前须另核实对应源码及许可义务。
- 桌面验证限无网临时 Xvfb。私有 socketpair、`-inetd`、禁止配置文件/远程命令/剪贴板；验协议 3.8、无额外认证、首个合成像素更新、无 TCP 监听、关闭写侧后服务端自行成功退出。桌面程序提前死亡、退出码异常、超时、普通 WebSocket 关闭或 EOF 一律不认可正常关页。仅 RFB 已连接后的 `pagehide` 专用 4000 关闭码可进入断开确认；不代表登录成功。
- 客户端只从通过门禁的本地 HEAD 与 origin/main 同一完整 SHA 读取。`novnc-rfb.bundle.js` 与 `novnc-source/` 一同交付；校验清单、构建配方、许可源包及 JS，缺任意一项拒绝。仅 JS 经回环服务，源码包与构建工具不入镜像，不从网络补取。离线复现时将 `novnc-source/` 内容和同级 JS 一起放入新的临时目录，按 `SOURCE.md` 操作。保持原 CSP；不支持 Tight、TightPNG、JPEG。

- `--books-kxo prepare` 仅准备。须先审定与后端 SHA 绑定的自包含 noVNC ESM（同目录 `novnc-rfb.bundle.js`，默认导出 RFB，不从外部加载资源）及受信镜像内的 `/usr/bin/x11vnc`、X11、Xss。缺件不可临时下载。先在无网、无登录卷下验证协议、权限与不监听，再执行下述原卷独占步骤。运维确认归属的 180 秒不是用户登录窗口。`KXO_WAITING_FOR_MANUAL_NOT_LIVE` 后安装器退出，常驻上下文暂停，网站仍未挂业务套接字。
- `--books-kxo manual` 只复核同一启动身份。根控制通道与业务 IPC 隔离；进程内新票排空后，本机仅在回环临时接收同用户、同源、单个连接，入口等候 120 秒，连接最长 30 分钟。只关闭本地网页，不要关闭远端 Chrome。正常关页、撤销桌面并确认断开后才显示 `KXO_DETACHED_NOT_VERIFIED`。此时可再通知完成；无等待回退计时器。异常断线、超时或失去独占则停用，不以断开代替确认，不自动重启。
- 本人明确完成后才可 `--books-kxo finish`。未满 60 秒空闲则不触发探针。确认同代、脱离、空闲及 KXO 尚未挂接业务后，`status` 只核实登录，不执行固定检索。临时接入后仍须按下文完成管理员真实检索验收，才正式登记该实例。失败恢复网站，保留暂停实例；不自动重试。普通前后端更新不切浏览器。
- `finish` 不授予下载权限。仅对已登记、能力核验通过的 KXO，另行使用 `--books-kxo-ingest enable` 或 `--books-kxo-ingest disable` 切换[管理员手动入库](../manga/README.md)。停用下载不等于交还原卷。
- `--books-kxo rollback` 限尚未接入的网站、已核实同代且无操作的暂停实例。按下文恢复原启动器。已启用或挂载中的 owner 需先另行安全下线，禁止强退、抢卷；不支持跨版本恢复或在业务仍挂载时重新登录。任何状态不明、SSH 异常立即停报。

`assets.py` 核对本机 MCR Playwright Python 1.65.3 noble ARM64 基础镜像 ID 和构建后层前缀；仅取固定 PyPI wheel（`requirements.txt` SHA-256）与 Microsoft 官方 seccomp（固定 SHA-256，漂移拒绝）。独立 wheels 上下文断网安装。策略只限该容器：保留 Chromium 沙箱与 AppArmor，允许沙箱内部 chroot、拒绝 io_uring、clone3 返回 ENOSYS；UID/GID 1001、全删能力、禁止提权、只读根、独立 tmpfs。无宿主端口、调试端口、Docker 接口和个人登录副本。每源独立内部网络，只通过无卷网关 CONNECT 对应站点 HTTPS，worker 只读挂 0700 目录内的 0600 Unix socket。

1. 记录旧容器 ID、唯一原卷设备与 inode、UID、启动与恢复策略；核对 `Last Version` 159.0.8154.6、镜像、网络和卷。若旧启动器运行时已有标记，停止交接并核实。新镜像先用空临时目录、断网 `smoke`，再验证网关；逐源禁用旧自动重启，仅向 PID、锁和协议一致的唯一 Chrome 客户端发送正常退出请求 `WM_DELETE_WINDOW`，不杀进程。确认容器退出、原挂载释放、无其他挂载/持有者或 Chromium 锁、身份一致。残留链接一律不交接；仅在未启动新 owner、未签标记、无实际持有者且三条均为原启动器的失效链接时，允许原容器原样恢复，由原浏览器判断能否启动，不清锁。`BROWSER_RECOVERY_REQUIRED` 需要人工核对，该源保持关闭。
2. `KXO_RELEASED_AWAIT_OPERATOR` 后仅授权运维可在 180 秒内通过保护通道独立确认。对本次根专属 `kxo.release` 加排他锁，核对首行旧容器完整 ID、设备与 inode，复核停机、独占、版本及恢复条件。按 [KXO 契约](../manga/README.md) 排他新建标记、核对内容和权限，向同一有锁记录追加其十进制 inode 及换行，落盘后释放锁。不能预置、代签用户声明或复制登录态。门禁收回记录，再核验停机、独占、身份及标记才放行。漫画馆库存另有独立标记，缺失不推断库存。Z-Library 只用原专属卷和 `owner.serve(context)`，不用 KXO 标记。
3. 仅精确同名的运行桌面可交接；同卷旧副本仅允许已核定的完整 ID、保留名、停止且 `restart=no`。原策略只接受 `no` 或 `unless-stopped`。失败先收回本次 owner 和网关，复核完全释放，仅收回本次确认且 inode、内容和权限仍匹配的标记。已具私有 `/tmp` 时启动原容器；已核定的旧 Z-Library 启动器没有私有临时目录，保留停用原件，以同镜像、同启动命令、仅原回环映射和干净私有 tmpfs 回交。Chrome、桌面和 RFB 健康后才恢复快照策略，不把 `no` 改为自动启动。无法证明安全则停报，绝不清锁。人工回交同样先禁用来源、停 owner、核实释放、收回归属再启动原桌面；禁止同时运行旧脚本。书架授权不参与回退。
4. `health` 仅测协议。KXO 交接探针只接受 `BROWSER_LOGIN_OK KXO`；Z-Library 仍须依次通过登录和固定非空检索。`BROWSER_PROBE_MS` 记录探针耗时，不是管理员验收回执。出现 `BOOKS_AWAIT_ADMIN_API` 后，运维经 SSH 在站点回环使用管理员 API 核对全局只读模式、完整来源集合及每个来源的非空真实检索。仅全部通过后，对本次根专属 `admin.release` 加排他锁、核验首行后端完整版本和本次新接入来源列表、追加 `VERIFIED` 和 LF 并落盘。失败或 240 秒超时回退，不用登录成功代替检索验收。
